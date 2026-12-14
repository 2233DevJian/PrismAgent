package dev.prism.agent

import org.junit.Assert.*
import org.junit.Test

class TaskIslandTest {
    private val task = TaskRecord("task", "private prompt", attempt = 2, lastStep = "已读取当前页面")
    private val turn = IslandTurn(task.id, task.attempt)
    private val live = ScreenState(task = task, activeTaskId = task.id, busy = true)

    @Test fun onlyActualWorkStartsAnIsland() {
        assertNull(ScreenState(task = task, busy = true).islandCard(null))
        assertNull(live.copy(activeTaskId = "another").islandCard(turn))
        val card = live.islandCard(null)!!
        assertEquals(turn, card.turn)
        assertEquals(task.lastStep, card.detail)
        assertFalse(card.toString().contains(task.prompt))
        assertEquals(card, live.copy(task = task.copy(reply = "streamed text")).islandCard(turn))
    }

    @Test fun onlyPendingHandoffsCanReappearOnLeavingTheEditor() {
        for (phase in listOf(TaskPhase.ACTION, TaskPhase.INPUT, TaskPhase.REVIEW)) {
            val ended = ScreenState(task = task.copy(phase = phase, note = "请解锁"))
            assertNull(ended.islandCard(null))
            assertNull(ended.islandCard(turn.copy(attempt = 1)))
            assertNull(ended.islandCard(turn.copy(id = "other")))
            val card = ended.islandCard(turn)!!
            assertEquals(phase, card.phase)
            assertEquals("请解锁", card.detail)
            assertEquals(card, ended.islandCard(null, background = true))
        }
    }

    @Test fun leavingShowsStandbyUntilThereIsRealWork() {
        val standby = ScreenState().islandCard(null, background = true)!!
        assertNull(standby.turn)
        assertNull(standby.phase)
        assertEquals("Prism 正在等待任务…", standby.label)
        assertNull(ScreenState().islandCard(null))
        assertEquals(standby, ScreenState(busy = true).islandCard(null, true))
        assertEquals(TaskPhase.RUNNING, live.islandCard(null, true)?.phase)
        for (phase in listOf(TaskPhase.COMPLETED, TaskPhase.PAUSED)) {
            val ended = live.copy(task = task.copy(phase = phase))
            assertNull(ended.islandCard(turn))
            assertEquals(standby, ended.islandCard(turn, true))
            assertEquals(standby, ended.copy(busy = false, activeTaskId = null).islandCard(null, true))
        }
    }

    @Test fun stopCannotAffectLaterTurnsOrIdleService() {
        assertTrue(live.acceptsStop(null, turn.id, turn.attempt))
        assertFalse(live.copy(task = task.copy(attempt = 3)).acceptsStop(null, turn.id, turn.attempt))
        assertFalse(live.copy(busy = false).acceptsStop(null, turn.id, turn.attempt))
    }
}
