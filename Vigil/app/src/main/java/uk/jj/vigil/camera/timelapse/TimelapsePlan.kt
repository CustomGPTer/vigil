// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera.timelapse

/** The rules for the daily time-lapse. Pure Kotlin, unit tested. */
object TimelapsePlan {
    /** One picture a minute: a full day plays back in a minute at [FPS]. */
    const val INTERVAL_MS = 60_000L
    const val FPS = 24

    /** Fewer pictures than this (about half an hour of watching) is not worth a film. */
    const val MIN_FRAMES = 30

    /** Pictures for days older than this are cleared even if no film could be made. */
    const val KEEP_FRAME_DAYS = 4

    /** Day folders (named yyyy-MM-dd) that are over and can be turned into a film, oldest first. */
    fun finishedDays(daysWithFrames: Collection<String>, today: String): List<String> =
        daysWithFrames.filter { DAY.matches(it) && it < today }.sorted()

    fun worthBuilding(frames: Int): Boolean = frames >= MIN_FRAMES

    /**
     * The film's size for pictures of [width] × [height]: no longer than [maxSide] on the long side,
     * and both sides a multiple of 16, which every phone's video encoder accepts.
     */
    fun outputSize(width: Int, height: Int, maxSide: Int = 1280): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 1280 to 720
        val scale = minOf(1f, maxSide.toFloat() / maxOf(width, height))
        fun fit(value: Int) = ((value * scale).toInt() / 16 * 16).coerceAtLeast(16)
        return fit(width) to fit(height)
    }

    /** Where a picture goes inside the film frame so it fits without stretching: left, top, width, height. */
    fun letterbox(srcW: Int, srcH: Int, dstW: Int, dstH: Int): IntArray {
        if (srcW <= 0 || srcH <= 0) return intArrayOf(0, 0, dstW, dstH)
        val scale = minOf(dstW.toFloat() / srcW, dstH.toFloat() / srcH)
        val w = (srcW * scale).toInt().coerceIn(1, dstW)
        val h = (srcH * scale).toInt().coerceIn(1, dstH)
        return intArrayOf((dstW - w) / 2, (dstH - h) / 2, w, h)
    }

    private val DAY = Regex("""\d{4}-\d{2}-\d{2}""")
}
