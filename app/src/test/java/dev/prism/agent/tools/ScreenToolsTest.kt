package dev.prism.agent.tools

import android.accessibilityservice.AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
import android.accessibilityservice.AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
import kotlinx.serialization.json.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ScreenToolsTest {
    @Test fun screenshotPairAdaptsToOemCountingEveryAttemptAndRemembersTheInterval() = runBlocking {
        var now = 0L
        val waits = mutableListOf<Long>()
        val attempts = mutableListOf<Long>()
        val checks = mutableListOf<Long>()
        val pacer = ScreenshotPacer({ now }) { waits += it; now += it }
        suspend fun take(pixels: Boolean) = pacer.capture({ checks += now }) {
            val previous = attempts.lastOrNull()
            attempts += now
            if (previous != null && now - previous < 1_200L) throw ScreenshotFailure(ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT)
            pixels
        }
        assertFalse(take(false))
        now += 200L // Time spent inspecting the first tree.
        assertTrue(take(true))
        now += 500L
        assertTrue(take(true))
        assertEquals(listOf(0L, 350L, 1_050L, 2_300L, 3_550L), attempts)
        assertEquals(attempts, checks)
        assertEquals(listOf(150L, 700L, 1_250L, 750L), waits)
    }

    @Test fun screenshotRetriesStopAtTheCapAndSecureWindowsFailOnFirstAttempt() = runBlocking {
        var now = 0L
        val pacer = ScreenshotPacer({ now }) { now += it }
        val attempts = mutableListOf<Long>()
        suspend fun reject(code: Int) = runCatching {
            pacer.capture({}) { attempts += now; throw ScreenshotFailure(code) }
        }.exceptionOrNull()
        assertEquals(ERROR_TAKE_SCREENSHOT_SECURE_WINDOW, (reject(ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) as ScreenshotFailure).code)
        assertEquals(listOf(0L), attempts)
        assertEquals(ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT, (reject(ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) as ScreenshotFailure).code)
        assertEquals(listOf(0L, 350L, 1_050L, 2_300L), attempts)
        assertEquals(ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT, (reject(ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) as ScreenshotFailure).code)
        assertEquals(listOf(3_550L, 4_800L), attempts.drop(4))
    }

    @Test fun safetyScanContinuesPastReturnedElementsButHasNodeAndTimeBounds() {
        assertEquals(180, MODEL_ROW_LIMIT)
        var now = 0L
        val wide = ScreenTreeBudget { now }
        repeat(2_048) { assertTrue(wide.takeNode()) }
        assertFalse(wide.takeNode())
        val slow = ScreenTreeBudget { now }
        now = 2_499_999_999L
        assertTrue(slow.takeNode())
        now++
        assertFalse(slow.takeNode())
    }

    @Test fun foregroundWaitRechecksPauseBeforeObservingAndBeforeEitherResult() {
        for (initiallyPaused in listOf(false, true)) for (matches in listOf(false, true)) {
            var paused = initiallyPaused
            var observations = 0
            assertThrows(ToolProblem::class.java) {
                runBlocking {
                    pollForeground(0L, { 0L }, { if (paused) throw ToolProblem("paused") }) {
                        observations++
                        paused = true
                        matches
                    }
                }
            }
            assertEquals(if (initiallyPaused) 0 else 1, observations)
        }
    }

    @Test fun protectsPasswordVariantsAndSystemApprovalPackages() {
        listOf(0x81, 0x91, 0xe1, 0x12, 0x20081).forEach { assertTrue(isPasswordInput(it)) }
        listOf(0, 1, 2, 0x21, 0x11, 0x10001).forEach { assertFalse(isPasswordInput(it)) }
        listOf("android", "com.google.android.permissioncontroller", "com.android.packageinstaller",
            "com.android.settings", "com.android.systemui", "com.miui.securitycenter").forEach { assertTrue(protectedUiPackage(it)) }
        assertFalse(protectedUiPackage("com.tencent.mobileqq"))
    }

    @Test fun emptyAndUnlabelledTreesNeedGuardedImageWhileLabelledElementsWorkDirectly() {
        assertTrue(screenReadNeedsImage(emptyList()))
        assertTrue(screenReadNeedsImage(listOf(buildJsonObject { put("viewId", "canvas"); put("clickable", true) })))
        for (label in listOf("text", "description", "hint")) {
            assertFalse(screenReadNeedsImage(listOf(buildJsonObject { put(label, "联系人") })))
        }
        assertThrows(ToolProblem::class.java) { requireVisualTree(false) }
        requireVisualTree(true)
    }

    @Test fun recognizedAppLockActivityIsSensitiveEvenInsideAnOrdinaryPackage() {
        assertTrue(isAppLockUi("example.phone", "example.phone.applock.VerifyActivity"))
        assertTrue(isAppLockUi("com.miui.securitycenter", "com.miui.applicationlock.AppLockActivity"))
        assertTrue(isAppLockUi("com.miui.securitycenter", "com.miui.applicationlock.ConfirmAccessControl"))
        assertTrue(isAppLockUi("example.applocker", null))
        assertFalse(isAppLockUi("com.tencent.mm", "com.tencent.mm.ui.LauncherUI"))
        assertFalse(isAppLockUi("com.tencent.mm", null))
    }

    @Test fun transientAndTimedOutObservationsRetryButAnUnstableWindowStops() = runBlocking {
        var attempts = 0
        val value = retryScreenObservation(attemptTimeoutMillis = 100L) {
            when (++attempts) {
                1 -> throw ScreenInTransition("no root")
                2 -> delay(5_000L)
            }
            "current window"
        }
        assertEquals("current window", value)
        assertEquals(3, attempts)
        attempts = 0
        assertThrows(ToolProblem::class.java) {
            runBlocking { retryScreenObservation<String> { attempts++; throw ScreenInTransition("unstable") } }
        }
        assertEquals(3, attempts)
    }

    @Test fun handoffAndTargetRejectionAreNeverRetried() {
        for (rejection in listOf(HumanActionRequired("locked"), ToolProblem("different window"))) {
            var attempts = 0
            val actual = assertThrows(rejection.javaClass) {
                runBlocking { retryScreenObservation<String> { attempts++; throw rejection } }
            }
            assertEquals(rejection.message, actual.message)
            assertEquals(1, attempts)
        }
    }

    @Test fun aTargetReadSurvivesANotificationShadeAndOnlySamplesTheRecoveredApp() = runBlocking {
        var probes = 0
        var reads = 0
        val result = observePastSystemUi(targeted = true) {
            if (++probes <= 2) throw systemUiHandoff(null, "NotificationShade")
            reads++
            "target snapshot"
        }
        assertEquals("target snapshot", result)
        assertEquals(3, probes)
        assertEquals(1, reads)
    }

    @Test fun persistentCoverHandsOffOnlyTheCoverAndAuthenticationIsImmediate() {
        val shade = systemUiHandoff(null, "通知栏")
        var attempts = 0
        val handoff = assertThrows(HumanActionRequired::class.java) {
            runBlocking { observePastSystemUi<Unit>(true) { attempts++; throw shade } }
        }
        assertSame(shade, handoff)
        assertTrue(handoff.message.orEmpty().contains("收起通知栏"))
        assertEquals(7, attempts)
        for ((targeted, obstruction) in listOf(false to shade, true to systemUiHandoff("BiometricPrompt", "系统验证"),
                true to HumanActionRequired("permission"), true to HumanActionRequired("locked"))) {
            attempts = 0
            assertSame(obstruction, assertThrows(HumanActionRequired::class.java) {
                runBlocking { observePastSystemUi<Unit>(targeted) { attempts++; throw obstruction } }
            })
            assertEquals(1, attempts)
        }
    }

    @Test fun onlyTheUnchangedTargetAreaCanReceiveScreenshotGestures() {
        val before = IntArray(48 * 48)
        val after = before.copyOf()
        for (y in 0..5) for (x in 0..5) after[y * 48 + x] = 0xffffff
        assertFalse(sameScreenPatch(before, after, 0, 0))
        assertTrue(sameScreenPatch(before, after, 500, 500))
        assertTrue(sameScreenPatch(before, after, 1000, 1000))
    }

    @Test fun gestureAndNodeToolsRequireReferencesWhileAppWaitDoesNotReadContents() {
        val catalog = ScreenTools.definitions.associateBy { it.getValue("name").jsonPrimitive.content }
        fun required(name: String) = catalog.getValue(name).getValue("inputSchema").jsonObject
            .getValue("required").jsonArray.map { it.jsonPrimitive.content }.toSet()
        assertEquals(setOf("snapshotId", "x", "y"), required("tap_point"))
        assertEquals(setOf("snapshotId", "x", "y"), required("long_press_point"))
        assertEquals(setOf("elementId"), required("long_press_element"))
        assertEquals(emptySet<String>(), required("navigate_home"))
        assertEquals(emptySet<String>(), required("navigate_recents"))
        assertEquals(setOf("elementId", "text"), required("set_text"))
        assertEquals(setOf("snapshotId", "text"), required("type_focused_text"))
        assertEquals(setOf("packageName"), required("wait_for_app"))
        assertEquals(emptySet<String>(), required("capture_screen"))
    }

    @Test fun focusedInputRequiresTheSameRealNonPasswordEditorAndFreshFocus() {
        assertTrue(canTypeInEditor("com.tencent.mm", "com.tencent.mm", 0x20001))
        assertFalse(canTypeInEditor("com.tencent.mm", "keyboard", 1))
        assertFalse(canTypeInEditor("com.tencent.mm", null, 1))
        assertFalse(canTypeInEditor("com.tencent.mm", "com.tencent.mm", 0))
        for (type in listOf(0x81, 0x91, 0xe1, 0x12)) {
            assertThrows(HumanActionRequired::class.java) { canTypeInEditor("app", "app", type) }
        }
        requireSameEditor(3L, 3L)
        for ((observed, current) in listOf(null to null, null to 3L, 3L to null, 3L to 4L)) {
            assertThrows(ToolProblem::class.java) { requireSameEditor(observed, current) }
        }
    }

    @Test fun focusTypingPreservesTheDraftAndIgnoresOnlySmallVisualChanges() {
        val draft = " Prism 中文\n🌈 "
        fun value(text: String) = buildJsonObject { put("text", text) }
        assertEquals(draft, screenInputText(value(draft), allowEmpty = false))
        assertEquals("", screenInputText(value(""), allowEmpty = true))
        assertThrows(ToolProblem::class.java) { screenInputText(value(""), allowEmpty = false) }
        assertThrows(ToolProblem::class.java) { screenInputText(value("a".repeat(8001)), allowEmpty = false) }
        val frame = IntArray(48 * 48)
        val blink = frame.copyOf().apply { this[17] = 0xffffff }
        assertTrue(sameInputFrame(frame, blink))
        assertFalse(sameInputFrame(frame, blink.apply { fill(0xffffff, 400, 600) }))
    }
}
