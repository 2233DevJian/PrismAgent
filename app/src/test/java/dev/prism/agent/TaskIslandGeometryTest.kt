package dev.prism.agent

import org.junit.Assert.*
import org.junit.Test

class TaskIslandGeometryTest {
    @Test fun redmiReportsATopInsetBandRatherThanTheLensOutline() {
        val island = TaskIslandGeometry.calculate(
            1220, 2712, listOf(IslandRect(577, 0, 643, 130)), 130, 3.25f
        )
        assertEquals(TaskIslandGeometry(610, 13, 266, 104, 32, true), island)
    }

    @Test fun actualLensBoundsTakePrecedenceOverTheStatusBarMidpoint() {
        val island = TaskIslandGeometry.calculate(
            1080, 2400, listOf(IslandRect(525, 27, 567, 69)), 120, 3f
        )
        assertTrue(island.wrapsCamera)
        assertEquals(546, island.centerX)
        assertEquals(48, island.top + island.height / 2)
        assertTrue(island.top + island.height + island.gap > 120)
    }

    @Test fun shortStatusBarStillKeepsTheCameraCentered() {
        val island = TaskIslandGeometry.calculate(
            360, 800, listOf(IslandRect(173, 0, 187, 24)), 24, 1f
        )
        assertTrue(island.wrapsCamera)
        assertEquals(0, island.top)
        assertEquals(24, island.height)
    }

    @Test fun uncertainCutoutsFallBackBelowTheStatusBar() {
        for (cutouts in listOf(
            emptyList(),
            listOf(IslandRect(24, 0, 40, 36)),
            listOf(IslandRect(130, 0, 230, 36)),
            listOf(IslandRect(172, -2, 188, 36)),
            listOf(IslandRect(172, 0, 188, 36), IslandRect(198, 0, 214, 36))
        )) {
            val island = TaskIslandGeometry.calculate(360, 800, cutouts, 28, 1f)
            assertFalse(island.wrapsCamera)
            assertEquals(180, island.centerX)
            assertTrue(island.top > if (cutouts.isEmpty()) 28 else 36)
        }
    }

    @Test fun landscapeSideCameraDoesNotPushTheIslandToMidScreen() {
        val island = TaskIslandGeometry.calculate(
            2712, 1220, listOf(IslandRect(0, 577, 130, 643)), 75, 3.25f
        )
        assertFalse(island.wrapsCamera)
        assertEquals(1356, island.centerX)
        assertTrue(island.top in 76..100)
    }
}
