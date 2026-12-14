package dev.prism.agent

import kotlin.math.abs

internal data class IslandRect(val left: Int, val top: Int, val right: Int, val bottom: Int)

/** Display coordinates in pixels. The gap separates the capsule from the touchable detail panel. */
internal data class TaskIslandGeometry(
    val centerX: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val gap: Int,
    val wrapsCamera: Boolean,
) {
    companion object {
        fun calculate(
            width: Int, height: Int, cutouts: List<IslandRect>, statusTop: Int, density: Float,
        ): TaskIslandGeometry {
            fun dp(value: Int) = (value * density).toInt().coerceAtLeast(1)
            val capsuleWidth = minOf(dp(82), width)
            val capsuleHeight = minOf(dp(32), height)
            val margin = dp(6)
            val upper = cutouts.filter {
                it.top < maxOf(statusTop, dp(56)) && it.bottom > 0 && it.bottom > it.top &&
                    it.right > it.left && it.left < width && it.right > 0
            }
            val safeTop = maxOf(statusTop, upper.maxOfOrNull { it.bottom } ?: 0)
            val below = TaskIslandGeometry(
                width / 2, (safeTop + margin).coerceAtMost(height - capsuleHeight),
                capsuleWidth, capsuleHeight, margin, false
            )
            val hole = upper.singleOrNull() ?: return below
            val x = (hole.left + hole.right) / 2
            val y = (hole.top + hole.bottom) / 2
            val diameter = hole.right - hole.left
            // The artwork leaves a 24 dp central opening. Side and wide notches also
            // risk covering status icons, so only wrap a single near-centre portrait hole.
            if (width >= height || width < dp(82) || abs(x - width / 2) > dp(4) ||
                x < capsuleWidth / 2 || x + (capsuleWidth + 1) / 2 > width ||
                diameter !in dp(4)..dp(24) || hole.top < 0 || hole.bottom > dp(56)
            ) return below

            // Some ROMs report the entire band above the safe inset (e.g. 0..130 on
            // Redmi); others report just the lens. Use the midpoint of the reported box.
            val h = minOf(capsuleHeight, y * 2)
            val lensHeight = if (hole.top == 0) diameter else hole.bottom - hole.top
            if (h < dp(22) || maxOf(diameter, lensHeight) > h) return below
            val top = y - h / 2
            return TaskIslandGeometry(
                x, top, capsuleWidth, h, (safeTop - top - h).coerceAtLeast(0) + margin, true
            )
        }
    }
}
