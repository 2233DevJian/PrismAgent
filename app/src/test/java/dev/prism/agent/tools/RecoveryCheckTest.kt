package dev.prism.agent.tools

import org.junit.Assert.*
import org.junit.Test

class RecoveryCheckTest {
    @Test fun screenAndIntentEffectsNeedTheVisibleResult() {
        for (effect in listOf("tap_element", "long_press_point", "swipe_screen", "scroll", "set_text", "type_focused_text",
            "navigate_home", "open_app", "compose_sms", "compose_email", "open_calendar_event_editor",
            "share_task_file", "search_web", "show_alarms", "request_timer")) {
            val check = RecoveryCheck()
            check.before(effect)
            check.gap()
            for (unrelated in listOf("list_task_files", "foreground_app", "search_calendar_events")) {
                assertNull(check.observed(check.before(unrelated), unrelated))
            }
            assertThrows(ToolProblem::class.java) { check.before("finish_task") }
            assertThrows(ToolProblem::class.java) { check.before("tap_point") }
            assertEquals(effect, check.observed(check.before("read_screen"), "read_screen"))
            check.before("finish_task")
        }
    }

    @Test fun providerAndFileEffectsOnlyAcceptEvidenceFromTheirDestination() {
        val cases = listOf(
            "save_current_screenshot" to "inspect_image",
            "import_folder_file" to "list_task_files",
            "export_task_file" to "list_folder_items",
            "create_calendar_reminder" to "read_calendar_reminder",
            "dismiss_notification" to "list_active_notifications",
            "write_clipboard_text" to "read_clipboard_text",
            "set_volume" to "get_volume",
        )
        for ((effect, observation) in cases) {
            val check = RecoveryCheck()
            check.before(effect)
            check.gap()
            assertNull(check.observed(check.before("capture_screen"), "capture_screen"))
            assertThrows(ToolProblem::class.java) { check.before(effect) }
            assertEquals(effect, check.observed(check.before(observation), observation))
            check.before(effect)
        }
    }

    @Test fun aReadStartedBeforeTheGapCannotVerifyTheResumedPage() {
        val check = RecoveryCheck()
        check.before("tap_point")
        val stale = check.before("capture_screen")
        check.gap()
        assertNull(check.observed(stale, "capture_screen"))
        assertThrows(ToolProblem::class.java) { check.before("compose_sms") }
        assertEquals("tap_point", check.observed(check.before("capture_screen"), "capture_screen"))
        check.before("compose_sms")
    }

    @Test fun aGapBeforeAnyMutationRequiresNoReconciliation() {
        val check = RecoveryCheck()
        check.before("read_screen")
        check.gap()
        check.before("finish_task")
    }

    @Test fun olderAndroidVerifiesAnAppLaunchByItsActualTargetOnly() {
        val check = RecoveryCheck(canObserveScreen = false)
        check.before("open_app", "sample.app")
        check.gap()
        assertThrows(ToolProblem::class.java) { check.before("finish_task") }
        val epoch = check.before("foreground_app")
        assertThrows(HumanActionRequired::class.java) { check.observed(epoch, "foreground_app", "other.app") }
        assertEquals("open_app", check.observed(epoch, "foreground_app", "sample.app"))
        check.before("finish_task")
    }

    @Test fun olderAndroidHandsOffWhenPackageIdentityCannotVerifyTheChange() {
        val check = RecoveryCheck(canObserveScreen = false)
        check.before("compose_email")
        check.gap()
        assertNull(check.observed(check.before("foreground_app"), "foreground_app", "sample.mail"))
        assertThrows(HumanActionRequired::class.java) { check.before("read_screen") }
        assertThrows(HumanActionRequired::class.java) { check.before("finish_task") }
    }
}
