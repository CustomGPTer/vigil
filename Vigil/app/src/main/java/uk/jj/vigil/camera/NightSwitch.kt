// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera

/**
 * Decides when slow-shutter night mode should be on. Pure Kotlin, unit tested.
 *
 * Letting the camera use longer exposures makes a dark picture brighter, which would switch night
 * mode straight off again if it only looked at brightness. So it goes on after the scene has been
 * dark for a few seconds and comes off only when the scene is properly bright again.
 */
class NightSwitch(
    private val darkBelow: Float = 40f,
    private val brightAbove: Float = 110f,
    private val darkForMs: Long = 5_000,
    private val brightForMs: Long = 10_000,
) {
    var on = false
        private set
    private var sinceMs = -1L

    /** @param meanLuma average brightness of the picture, 0 to 255 */
    fun update(meanLuma: Float, nowMs: Long): Boolean {
        val wantsChange = if (on) meanLuma > brightAbove else meanLuma < darkBelow
        if (!wantsChange) {
            sinceMs = -1
            return on
        }
        if (sinceMs < 0) sinceMs = nowMs
        if (nowMs - sinceMs >= (if (on) brightForMs else darkForMs)) {
            on = !on
            sinceMs = -1
        }
        return on
    }

    fun reset() {
        on = false
        sinceMs = -1
    }

    companion object {
        /**
         * The frame-rate range that lets the camera expose longest: the one with the lowest minimum
         * (and, between equals, the highest maximum). Null if nothing goes below 15 frames a second,
         * in which case night mode would change nothing.
         */
        fun pickRange(ranges: List<Pair<Int, Int>>): Pair<Int, Int>? =
            ranges.filter { it.first in 1..14 && it.second >= it.first }
                .sortedWith(compareBy<Pair<Int, Int>> { it.first }.thenByDescending { it.second })
                .firstOrNull()
    }
}
