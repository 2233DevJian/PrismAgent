package dev.prism.agent.tools

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ShareLifetimeTest {
    @get:Rule val temp = TemporaryFolder()
    private val now = 1_800_000_000_000L
    private fun snapshot(letter: Char) = File(temp.root, letter.toString().repeat(64))

    @Test fun evictsExpiredAndThenOldestFilesWhileProtectingANewHandoff() {
        val bytes = ByteArray(4)
        val expired = snapshot('a')
        val old = snapshot('b')
        val recent = snapshot('c')
        saveSharedSnapshot(expired, bytes, now - SHARE_EXPIRY_MS, 16)
        saveSharedSnapshot(old, bytes, now - SHARE_READ_WINDOW_MS, 16)
        saveSharedSnapshot(recent, bytes, now - 1000, 16)
        val latest = snapshot('d')
        saveSharedSnapshot(latest, bytes, now, 8)
        assertFalse(expired.exists()); assertFalse(old.exists())
        assertArrayEquals(bytes, recent.readBytes()); assertArrayEquals(bytes, latest.readBytes())
        assertThrows(ToolProblem::class.java) { saveSharedSnapshot(snapshot('e'), bytes, now + 1, 8) }
        assertArrayEquals(bytes, recent.readBytes()); assertArrayEquals(bytes, latest.readBytes())
        assertFalse(snapshot('e').exists())
    }

    @Test fun expiryRunsEvenBelowBudgetAndResharingRenewsTheReadWindow() {
        val target = snapshot('a')
        val bytes = byteArrayOf(1)
        saveSharedSnapshot(target, bytes, now - SHARE_READ_WINDOW_MS, 1)
        saveSharedSnapshot(target, bytes, now, 1)
        assertThrows(ToolProblem::class.java) { saveSharedSnapshot(snapshot('b'), bytes, now + 1, 1) }
        assertArrayEquals(bytes, target.readBytes())
        saveSharedSnapshot(snapshot('c'), bytes, now + SHARE_EXPIRY_MS, 30)
        assertFalse(target.exists())
    }

    @Test fun rotatingWhileImportingRunsOneJobAndDeliversOneResult() = runBlocking {
        val calls = AtomicInteger()
        val finish = CompletableDeferred<Unit>()
        val job = ShareImportJob("original-task", temp.root) {
            calls.incrementAndGet()
            finish.await()
            "已导入"
        }
        val original = async(start = CoroutineStart.UNDISPATCHED) { job.takeResult() }
        original.cancelAndJoin()
        assertFalse(job.delivered)
        finish.complete(Unit)
        val resumed = List(2) { async { job.takeResult() } }.awaitAll()
        assertEquals("original-task", job.task)
        assertEquals(listOf(ShareResult(true, "已导入")), resumed.filterNotNull())
        assertEquals(1, calls.get())
        assertTrue(job.delivered)
        assertNull(job.takeResult())
    }

    @Test fun aShareWithNoSuccessfulImportHasAFailureResult() = runBlocking {
        val job = ShareImportJob(null, temp.root) { throw ToolProblem("没有可读取的文件") }
        assertEquals(ShareResult(false, "没有可读取的文件"), job.takeResult())
        assertNull(job.takeResult())
    }

    @Test fun recreatedShareDeliversCompletedReceiptWithoutReopeningTheSource() = runBlocking {
        val first = ShareImportJob("original-task", temp.root) { "成功接收两份" }
        val expected = first.takeResult()
        val restored = ShareImportJob(first.task, temp.root, first.id) { error("completed source reopened") }
        assertEquals(expected, restored.takeResult())
    }
}
