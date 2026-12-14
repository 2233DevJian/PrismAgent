package dev.prism.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyOutputTest {
    @Test fun streamChunksExtendOneMessageAndDistinctMessagesRetainTheirOffsets() {
        val task = TaskRecord("fixture", "检查文件").appendReply("先核", false)
            .appendReply("对🌈", false).appendReply("已经", true).appendReply("核对。", false)
        assertEquals("先核对🌈\n\n已经核对。", task.reply)
        assertEquals(listOf("先核对🌈\n\n".length), task.replyBreaks)
        val next = task.continueWith("继续")
        assertEquals(task.replyBreaks, next.previousTurns.single().replyBreaks)
        assertTrue(next.replyBreaks.isEmpty())
    }

    @Test fun clippingTheReplyKeepsOnlyBreaksInsideTheRetainedText() {
        val task = TaskRecord("fixture", "测试").appendReply("abc", false)
            .appendReply("x".repeat(47_996), true).appendReply("🌈fin", true)
        val tail = task.replyBreaks.single()
        assertEquals("🌈fin", task.reply.substring(tail))
        assertEquals(task.reply.length - "🌈fin".length, tail)
        assertEquals(task, task.appendReply("", true))
    }
}
