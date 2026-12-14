package dev.prism.agent

import org.junit.Assert.*
import org.junit.Test

class OnboardingTest {
    @Test fun firstUseAndLegacyUserWithoutMarker() {
        assertEquals("&onboarding=intro", OnboardingProgress.resolve(null, null) { false }.query)
        assertEquals("", OnboardingProgress.resolve(null, null) { true }.query)
    }

    @Test fun resumeOrReplayTakesPrecedenceOverOtherAppSettings() {
        for (step in listOf("intro", "lit", "appearance", "providers", "permissions", "done")) {
            assertEquals(step, OnboardingProgress.resolve(step, null) { error("unnecessary migration") }.step)
        }
        val interrupted = OnboardingProgress.resolve("providers", "gemini") { true }
        assertEquals("&onboarding=providers&provider=gemini", interrupted.query)
    }

    @Test fun onlyKnownValuesCanReachThePageUrl() {
        assertNull(OnboardingProgress.parse("intro&theme=light", null))
        assertEquals("&onboarding=providers", OnboardingProgress.parse("providers", "other#secret")?.query)
        assertEquals("&onboarding=permissions", OnboardingProgress.parse("permissions", "chatgpt")?.query)
        assertEquals("", OnboardingProgress.resolve("unknown", null) { true }.query)
    }

    @Test fun interruptionDuringIlluminationRestoresTheFinishedLogo() {
        val lighting = requireNotNull(OnboardingProgress.parse("lighting", null))
        assertTrue(lighting.darkBars(false))
        val restored = OnboardingProgress.resolve(lighting.savedStep, null) { true }
        assertEquals("&onboarding=lit", restored.query)
        assertFalse(restored.darkBars(true))
        assertTrue(OnboardingProgress.done.darkBars(true))
        assertFalse(OnboardingProgress.done.darkBars(false))
    }
}
