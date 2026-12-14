package dev.prism.agent.tools

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.view.Gravity
import android.widget.TextView
import android.widget.Toast
import dev.prism.agent.MainActivity
import dev.prism.agent.PrismFonts
import dev.prism.agent.PrismState
import dev.prism.agent.nativeTheme
import dev.prism.agent.runtime.replaceFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.*

class ShareImportActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var work: ShareImportJob? = null
    private var delivery: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(nativeTheme(this))
        super.onCreate(savedInstanceState)
        if (savedInstanceState?.getBoolean("delivered") == true) { finish(); return }
        PrismState.load(this)
        @Suppress("DEPRECATION")
        val retained = lastNonConfigurationInstance as? ShareImportJob
        work = retained ?: run {
            val task = if (savedInstanceState == null) PrismState.changes.value.activeTaskId else savedInstanceState.getString("target")
            val id = savedInstanceState?.getString("receipt")?.let(UUID::fromString) ?: UUID.randomUUID()
            val app = applicationContext
            val share = Intent(intent)
            ShareImportJob(task, File(app.noBackupFilesDir, "share-receipts"), id) { importShare(app, share, task) }
        }
        setContentView(TextView(this).apply {
            typeface = PrismFonts.ui(this@ShareImportActivity)
            gravity = Gravity.CENTER
            textSize = 18f
            text = "Prism 正在接收附件…"
        })
    }

    override fun onStart() {
        super.onStart()
        val job = work ?: return
        delivery = scope.launch {
            val result = job.takeResult()
            if (result != null) Toast.makeText(this@ShareImportActivity, result.message, Toast.LENGTH_LONG).show()
            if (result?.received == true && job.task == null) startActivity(Intent(this@ShareImportActivity, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            finish()
        }
    }

    override fun onStop() { delivery?.cancel(); super.onStop() }
    override fun onRetainNonConfigurationInstance(): Any? = work
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("target", work?.task)
        outState.putString("receipt", work?.id?.toString())
        outState.putBoolean("delivered", work?.delivered == true)
    }
    override fun onDestroy() {
        scope.cancel()
        if (!isChangingConfigurations) work?.cancel()
        super.onDestroy()
    }
}

internal data class ShareResult(val received: Boolean, val message: String)

internal class ShareImportJob(val task: String?, private val directory: File, val id: UUID = UUID.randomUUID(),
                             import: suspend () -> String) {
    private val receipt = File(directory, "$id.receipt")
    private val result = CoroutineScope(Dispatchers.IO).async {
        // Completed batches deliver the stored outcome. Unfinished batches retry against FileTools' content index.
        if (receipt.isFile) try {
            return@async DataInputStream(receipt.inputStream()).use { ShareResult(it.readBoolean(), it.readUTF()) }
        } catch (_: IOException) { /* A missing or incomplete receipt can be rebuilt. */ }
        val value = try { ShareResult(true, import()) }
        catch (e: CancellationException) { throw e }
        catch (e: ToolProblem) { ShareResult(false, e.message ?: "无法接收附件。") }
        catch (_: Exception) { ShareResult(false, "无法接收附件。请核对来源文件和读取授权。") }
        try {
            synchronized(receiptLock) {
                replaceFile(receipt) { temp -> DataOutputStream(temp.outputStream()).use {
                    it.writeBoolean(value.received)
                    it.writeUTF(value.message.take(600))
                } }
                val others = directory.listFiles().orEmpty().filter { it != receipt }.sortedByDescending(File::lastModified)
                val cutoff = System.currentTimeMillis() - 7 * 24 * 3_600_000L
                others.forEachIndexed { i, file ->
                    if (i >= 63 || file.lastModified() < cutoff || file.extension == "tmp") file.delete()
                }
            }
            value
        } catch (_: IOException) { value.copy(message = value.message + " 本次接收回执未能保存。") }
    }
    private val consumed = java.util.concurrent.atomic.AtomicBoolean()
    val delivered get() = consumed.get()
    suspend fun takeResult() = result.await().takeIf { consumed.compareAndSet(false, true) }
    fun cancel() = result.cancel()
    private companion object { val receiptLock = Any() }
}

@Suppress("DEPRECATION")
private fun importShare(context: Context, intent: Intent, task: String?): String {
    val uris = linkedSetOf<Uri>()
    when (intent.action) {
        Intent.ACTION_VIEW -> Unit
        Intent.ACTION_SEND -> {
            val uri = if (Build.VERSION.SDK_INT >= 34) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri
            uri?.let(uris::add)
        }
        Intent.ACTION_SEND_MULTIPLE -> {
            val values: List<*>? = if (Build.VERSION.SDK_INT >= 34)
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else intent.getParcelableArrayListExtra<Parcelable>(Intent.EXTRA_STREAM)
            values?.filterIsInstanceTo(uris)
        }
        else -> throw ToolProblem("无法识别的文件分享方式。")
    }
    intent.data?.let(uris::add)
    intent.clipData?.let { clip ->
        for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(uris::add)
    }
    val files = FileTools(context)
    var count = 0
    val failures = mutableListOf<String>()
    for (uri in uris) {
        try { files.importUri(uri, task); count++ }
        catch (e: ToolProblem) { failures += e.message ?: "文件无法读取" }
        catch (_: Exception) { failures += "文件无法读取" }
    }
    if (uris.isEmpty()) {
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        if (intent.action != Intent.ACTION_SEND || text.isNullOrBlank())
            throw ToolProblem("没有收到文件。请在来源应用选择「分享文件」，或在 Prism 中导入。")
        files.importSharedText(text, task)
        count++
    }
    if (count == 0) throw ToolProblem("附件接收失败：${failures.firstOrNull() ?: "没有可读取的文件"}")
    val destination = if (task == null) "待加入任务" else "已加入当前任务"
    return "已接收 $count 份附件，$destination。" +
        if (failures.isEmpty()) "" else "另有 ${failures.size} 份失败：${failures.first()}"
}
