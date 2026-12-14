package dev.prism.agent.skills

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import dev.prism.agent.runtime.replaceFile
import dev.prism.agent.runtime.sha256Hex
import java.io.File
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption

/** Only the app-private ledger can claim a guest file. Codex also discovers unrelated user skills here. */
internal class SkillInstallation(private val app: Context) {
    private val ledger = app.getSharedPreferences("prism-installed-skill-hashes", Context.MODE_PRIVATE)

    fun sync(skills: List<BundledSkill>) {
        val desired = skills.associateBy { it.name }
        // Pin each real directory. A guest symlink or a renamed ancestor cannot redirect writes outside it.
        inDirectory(app.noBackupFilesDir) { base ->
            inDirectory(File(base, "linux")) { linux ->
                inDirectory(File(linux, "home")) { home ->
                    inDirectory(File(home, ".agents"), create = true) { agents ->
                        inDirectory(File(agents, "skills"), create = true) { root ->
                            for (id in (desired.keys + ledger.all.keys + legacy.keys)) {
                                require(skillId.matches(id)) { "技能安装记录中包含无效标识。" }
                                syncOne(root, id, desired[id])
                            }
                        }
                    }
                }
            }
        }
    }

    private fun syncOne(root: File, id: String, wanted: BundledSkill?) {
        val directory = File(root, id)
        val tracked = ledger.getStringSet(id, emptySet()).orEmpty()
        val exists = Files.exists(directory.toPath(), LinkOption.NOFOLLOW_LINKS)
        if (exists && !Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            check(wanted == null) { "技能 $id 的路径被其他文件或符号链接占用。" }
            mark(id, emptySet())
            return
        }
        if (!exists && wanted == null) {
            mark(id, emptySet())
            return
        }
        val desiredHash = wanted?.markdown?.byteInputStream()?.use(::sha256Hex)
        if (!exists) {
            // Persist intent before creating the directory, so interrupted first installs can resume.
            mark(id, setOf(checkNotNull(desiredHash)))
        }
        var removeDirectory = false
        inDirectory(directory, create = !exists) { pinned ->
            val file = File(pinned, "SKILL.md")
            val path = file.toPath()
            val hasFile = Files.exists(path, LinkOption.NOFOLLOW_LINKS)
            val current = if (hasFile && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                Files.size(path) <= SkillBook.MAX_MARKDOWN_BYTES) {
                Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use(::sha256Hex)
            } else null
            val knownFile = current != null && (current in tracked || legacy[id] == current)
            val owned = knownFile || (!hasFile && (!exists || tracked.isNotEmpty()))
            if (!owned) {
                check(wanted == null) { "技能 $id 已有其他来源的目录或内容，无法覆盖。" }
                mark(id, emptySet())
                return@inDirectory
            }
            if (wanted == null) {
                if (hasFile) Files.delete(path)
                removeDirectory = true
            } else {
                val hash = checkNotNull(desiredHash)
                if (current != hash) {
                    // Both old and intended bytes are legitimate after a crash around the atomic rename.
                    mark(id, listOfNotNull(current, hash).toSet())
                    replaceFile(file) { it.writeText(wanted.markdown, Charsets.UTF_8) }
                }
                mark(id, setOf(hash))
            }
        }
        if (removeDirectory) {
            // Never walk the subtree. User-added supporting files stay in their original directory.
            try {
                if (Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(directory.toPath())
            } catch (_: DirectoryNotEmptyException) {
                mark(id, setOf("directory"))
                return
            }
            mark(id, emptySet())
        }
    }

    private fun mark(id: String, hashes: Set<String>) {
        if (ledger.getStringSet(id, emptySet()).orEmpty() == hashes) return
        val edit = ledger.edit()
        if (hashes.isEmpty()) edit.remove(id) else edit.putStringSet(id, hashes)
        check(edit.commit()) { "无法记录技能 $id 的安装状态。" }
    }

    private fun inDirectory(file: File, create: Boolean = false, action: (File) -> Unit) {
        if (create && !Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(file.toPath())
        val raw = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
        val handle = try {
            check(OsConstants.S_ISDIR(Os.fstat(raw).st_mode)) { "技能路径必须为真实目录。" }
            ParcelFileDescriptor.dup(raw)
        } finally { Os.close(raw) }
        handle.use { action(File("/proc/self/fd/" + it.fd)) }
    }

    private companion object {
        // Prior APKs installed these exact seven normalized UTF-8 payloads without an ownership ledger.
        val legacy = mapOf(
            "prism-calendar" to "929f4d5d24143830cd14ea420555cc42da50326aeae80b03581abc978e38e1fd",
            "prism-files" to "3c3f4fb77d169d6a7eb9bbe1dd72da484b693330141bf540fac9d839c56cc159",
            "prism-pdf" to "ef8363ef8da66ffb3adde25b294300bcdd2736e1f458dbb57535a8e5273daa9e",
            "prism-phone" to "4b5eddbed379cc6846092befc11c108fe8bf0b6864b892f48b221d015ef31592",
            "prism-sheets" to "6eb6ad2dbf8a1b3f743cc8997f5dcbc2b92858ae67916c6fe218cced598b380e",
            "prism-slides" to "f5d45041324488a9d894a646e561a3628fa53c67f280df7ec718d0a39c307933",
            "prism-word" to "ddf2cb88856393d1d71e1a0689c175bb20e14c78853baecda1233afdb999ed78",
        )
    }
}
