package dev.prism.agent.runtime

import android.content.Context
import dev.prism.agent.skills.SkillBook
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.TimeUnit

/** Android owns the executable files. PRoot supplies their Linux pathnames and guest filesystem. */
class LinuxRuntime(context: Context) {
    private val app = context.applicationContext
    private val native = File(app.applicationInfo.nativeLibraryDir)
    private val state = File(app.noBackupFilesDir, "linux")
    private val root = File(state, "alpine-3.22.2-v1")
    private val home = File(state, "home")
    private val workspace = File(state, "workspace")
    private val scratch = File(app.cacheDir, "proot")
    private val marker = File(state, "verified")
    private val manifest by lazy {
        app.assets.open("runtime/manifest.txt").bufferedReader().useLines { lines ->
            lines.map { line ->
                val (kind, path, size, digest) = line.split(' ')
                PayloadFile(kind == "elf", path, size.toLong(), digest)
            }.toList()
        }
    }
    // PackageManager assigns a new install path on replacement. Re-verify the signed APK's
    // extracted native files once per installation, including on upgrades to the same version.
    private val stamp get() = "v3\n$CODEX_VERSION\n${app.applicationInfo.sourceDir}"
    private fun location(item: PayloadFile) = File(if (item.native) native else root, item.path)

    val ready: Boolean
        get() = File(home, ".codex").isDirectory && marker.isFile && marker.readText() == stamp && manifest.all {
            val file = location(it)
            file.isFile && file.length() == it.size && (!it.native || file.canExecute())
        } && links.all { (name, target) ->
            val path = File(root, name).toPath()
            Files.isSymbolicLink(path) && Files.readSymbolicLink(path).toString() == target
        }

    suspend fun prepare(onProgress: (String) -> Unit) = withContext(Dispatchers.IO) {
        installMutex.withLock {
            check("arm64-v8a" in Build.SUPPORTED_ABIS) { "需要支持 arm64-v8a 的 Android 手机。" }
            listOf(state, home, workspace, scratch).forEach(::directory)
            SkillBook(app).install(home)
            ensureCodexHome(home)
            if (ready) return@withLock
            marker.delete()
            onProgress("正在校验随 APK 安装的 ARM64 Linux、Codex $CODEX_VERSION 和工具宿主…")
            for (item in manifest) {
                currentCoroutineContext().ensureActive()
                val file = location(item)
                if (item.native) {
                    item.checkFile(file)
                    check(file.canExecute()) { "系统未释放可执行的原生库：${item.path}" }
                } else {
                    replaceFile(file) { temp ->
                        app.assets.open("runtime/base/${item.path}").use { input ->
                            temp.outputStream().use { out -> input.copyTo(out) }
                        }
                        item.checkFile(temp)
                    }
                }
            }
            listOf("dev", "proc", "tmp", "root", "workspace", "bin", "lib", "usr/bin", "usr/local/bin")
                .forEach { directory(File(root, it)) }
            guestExecutables.values.forEach { File(root, it.removePrefix("/")).createNewFile() }
            links.forEach { (name, target) ->
                val path = File(root, name).toPath()
                if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) Files.delete(path)
                Files.createSymbolicLink(path, File(target).toPath())
            }
            replaceFile(File(root, "etc/hosts")) { it.writeText(GuestDns.LOCALHOST) }
            onProgress("正在手机上试运行 Linux、Codex 及同版工具宿主…")
            probe()
            onProgress("正在检查 Codex 会话握手和账号状态接口…")
            probeAppServer()
            currentCoroutineContext().ensureActive()
            replaceFile(marker) { it.writeText(stamp) }
        }
    }

    fun startAppServer(mcpUrl: String, bearerToken: String): Process {
        check(ready) { "请先准备 Linux 运行环境。" }
        SkillBook(app).install(home)
        require(bearerToken.isNotBlank() && '\u0000' !in bearerToken)
        val args = appServerArguments(mcpUrl)
        val dns = GuestDns(app, File(root, "etc"))
        try {
            dns.start()
            return launch(args, mapOf("PRISM_MCP_TOKEN" to bearerToken)).also { process ->
                Thread({ try { process.waitFor() } finally { dns.close() } }, "prism-runtime-exit")
                    .apply { isDaemon = true }.start()
            }
        } catch (e: Throwable) {
            dns.close()
            throw e
        }
    }

    private suspend fun probe() {
        // PRoot must detranslate /proc/self/exe to the guest name. Codex uses this same kernel
        // path to find its sibling code-mode host. A shell check also exercises Alpine's musl.
        val script = """
            set -e
            test "$(/bin/busybox readlink /proc/self/exe)" = /bin/busybox
            test "$($CODEX --version)" = "codex-cli $CODEX_VERSION"
            $CODE_MODE_HOST --help 2>&1
        """.trimIndent()
        val process = launch(listOf("/bin/sh", "-c", script), emptyMap())
        // Keep host/PRoot diagnostics off the PID and guest-output pipe.
        val diagnostics = Thread({
            runCatching { process.errorStream.use { stream ->
                val buffer = ByteArray(4096)
                while (stream.read(buffer) >= 0) { /* drain */ }
            } }
        }, "prism-probe-diagnostics").apply { isDaemon = true; start() }
        val tail = StringBuilder()
        val reader = Thread({
            runCatching { process.inputStream.bufferedReader().use { source ->
                val chunk = CharArray(1024)
                while (true) {
                    val read = source.read(chunk)
                    if (read < 0) break
                    synchronized(tail) {
                        tail.append(chunk, 0, read)
                        if (tail.length > 4096) tail.delete(0, tail.length - 4096)
                    }
                }
            } }
        }, "prism-probe-output").apply { isDaemon = true; start() }
        try {
            process.outputStream.close()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                currentCoroutineContext().ensureActive()
                check(System.nanoTime() < deadline) { "手机上的 Linux 启动检查超时。" }
            }
            reader.join(1000)
            diagnostics.join(1000)
            val output = synchronized(tail) { tail.toString() }
            check(process.exitValue() == 0 && "--listen" in output && "grpc+stdio://" in output) {
                "手机上的 Linux/Codex 启动检查失败（${process.exitValue()}）。$output"
            }
        } finally {
            process.terminateAndClose()
        }
    }

    private suspend fun probeAppServer() {
        val isolated = Files.createTempDirectory(app.cacheDir.toPath(), "prism-probe-").toFile()
        try {
            val testHome = File(isolated, "home")
            val testWorkspace = File(isolated, "workspace")
            ensureCodexHome(testHome)
            directory(testWorkspace)
            val process = launch(appServerArguments(), emptyMap(), testHome, testWorkspace)
            checkAppServerHandshake(process)
        } finally {
            // Codex creates symbolic links for its own helpers. Walk without following them.
            Files.walk(isolated.toPath()).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    private fun launch(
        arguments: List<String>, extraEnv: Map<String, String>,
        guestHome: File = home, guestWorkspace: File = workspace,
    ): Process {
        directory(scratch)
        val proot = File(native, "libopencode_android_proot.so")
        val command = buildList {
            add(proot.absolutePath)
            addAll(listOf("--kill-on-exit", "-0", "-r", root.absolutePath))
            for (bind in listOf("/dev", "/proc", "$guestHome:/root", "$guestWorkspace:/workspace")) {
                addAll(listOf("-b", bind))
            }
            guestExecutables.forEach { (file, path) -> addAll(listOf("-b", "${File(native, file)}:$path")) }
            addAll(listOf("-w", "/workspace"))
            addAll(arguments)
        }
        val builder = ProcessBuilder(listOf("/system/bin/sh", "-c", "echo \$\$; exec \"\$@\"", "prism") + command)
            .directory(state)
        builder.environment().apply {
            clear()
            putAll(mapOf(
                "PROOT_LOADER" to File(native, "libopencode_android_proot_loader.so").absolutePath,
                "PROOT_TMP_DIR" to scratch.absolutePath, "LD_LIBRARY_PATH" to native.absolutePath,
                "PATH" to "/usr/local/bin:/usr/bin:/bin", "HOME" to "/root", "CODEX_HOME" to "/root/.codex",
                "USER" to "root", "LOGNAME" to "root", "SHELL" to "/bin/sh", "TMPDIR" to "/tmp",
                "LANG" to "C.UTF-8", "TERM" to "dumb", "TZ" to "UTC",
                "SSL_CERT_FILE" to "/etc/ssl/certs/ca-certificates.crt",
                "SSL_CERT_DIR" to "/etc/ssl/certs",
            ))
            putAll(extraEnv)
        }
        return TracedProcess.start(builder)
    }

    private companion object {
        val installMutex = Mutex()
        val links = mapOf("bin/sh" to "busybox", "usr/bin/env" to "../../bin/busybox",
            "lib/libc.musl-aarch64.so.1" to "ld-musl-aarch64.so.1", "etc/ssl/cert.pem" to "certs/ca-certificates.crt")
        fun directory(file: File) {
            check(file.isDirectory || file.mkdirs()) { "无法创建运行目录：$file" }
        }
    }
}
