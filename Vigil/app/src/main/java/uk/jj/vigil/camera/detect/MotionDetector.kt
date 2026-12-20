// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.camera.detect

import uk.jj.vigil.core.NormRect
import kotlin.math.abs

/** Result of looking at one frame. */
data class MotionResult(
    /** True when real movement has been seen on consecutive frames. */
    val moving: Boolean,
    /** Share of the watched picture that changed, 0..1. */
    val fraction: Float,
    /** Where the change was, in picture-relative units; null when nothing changed. */
    val region: NormRect?,
    /** Average brightness of the frame, 0..255. Used for low-light boost. */
    val meanLuma: Float,
    /** True when most of the picture changed at once (lights switched, camera knocked). */
    val globalChange: Boolean,
    /** How much brightness varies across the picture (standard deviation). Near zero means a flat, featureless view. */
    val spread: Float = 0f,
)

/**
 * Movement detection on a small brightness grid.
 *
 * Each frame is compared with a slowly-adapting background. Overall brightness shifts (a cloud, a
 * lamp, auto-exposure) are cancelled out before comparing, isolated single-cell flicker is ignored,
 * and movement has to persist for more than one frame before it counts.
 *
 * Pure Kotlin with no Android types, so it is covered by unit tests.
 */
class MotionDetector(val width: Int, val height: Int) {

    private val background = FloatArray(width * height)
    private val changed = BooleanArray(width * height)
    private var ignore = BooleanArray(width * height)
    private var watchedCells = width * height
    private var primed = false
    private var streak = 0
    private var settleFrames = 0
    private var previousMean = 0f

    /** 1..100. Higher reacts to smaller and fainter movement. */
    var sensitivity: Int = 55
        set(value) { field = value.coerceIn(1, 100) }

    /**
     * Sets where to look.
     * @param ignored areas that are never examined (privacy masks and "ignore" zones)
     * @param watched if not empty, only cells inside one of these are examined ("watch" zones)
     */
    fun setAreas(ignored: List<NormRect>, watched: List<NormRect> = emptyList()) {
        val next = BooleanArray(width * height)
        var count = 0
        for (y in 0 until height) {
            val cy = (y + 0.5f) / height
            for (x in 0 until width) {
                val cx = (x + 0.5f) / width
                fun inside(r: NormRect) = cx >= r.left && cx <= r.right && cy >= r.top && cy <= r.bottom
                val skip = ignored.any(::inside) || (watched.isNotEmpty() && watched.none(::inside))
                next[y * width + x] = skip
                if (!skip) count++
            }
        }
        ignore = next
        watchedCells = count
    }

    /** Cells inside these areas are never examined. */
    fun setIgnoredAreas(areas: List<NormRect>) = setAreas(areas)

    /** Forget the background, for example after the lens or torch is switched. */
    fun reset() {
        primed = false
        streak = 0
        settleFrames = 0
    }

    /**
     * @param luma brightness per cell, row by row, values 0..255, length [width] × [height].
     */
    fun process(luma: ByteArray): MotionResult {
        require(luma.size >= width * height) { "luma grid too small" }
        val n = width * height

        var sumCur = 0L
        var sumSquares = 0L
        for (i in 0 until n) {
            val v = luma[i].toInt() and 0xFF
            sumCur += v
            sumSquares += v * v
        }
        val meanCur = sumCur.toFloat() / n
        val spread = kotlin.math.sqrt((sumSquares.toFloat() / n - meanCur * meanCur).coerceAtLeast(0f))

        if (!primed) {
            for (i in 0 until n) background[i] = (luma[i].toInt() and 0xFF).toFloat()
            primed = true
            settleFrames = SETTLE_FRAMES
            previousMean = meanCur
            return MotionResult(false, 0f, null, meanCur, false, spread)
        }

        var sumBg = 0f
        for (i in 0 until n) sumBg += background[i]
        val meanBg = sumBg / n
        val shift = meanCur - meanBg

        // Brightness difference a cell must exceed: 38 at the least sensitive, 9 at the most.
        val cellThreshold = 38f - (sensitivity - 1) * (29f / 99f)

        var count = 0
        for (i in 0 until n) {
            val cur = (luma[i].toInt() and 0xFF).toFloat()
            val isChanged = !ignore[i] && abs(cur - shift - background[i]) > cellThreshold
            changed[i] = isChanged
        }

        // Drop lone cells: a changed cell only counts with at least one changed neighbour.
        var minX = width; var minY = height; var maxX = -1; var maxY = -1
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                if (!changed[i]) continue
                val hasNeighbour =
                    (x > 0 && changed[i - 1]) || (x < width - 1 && changed[i + 1]) ||
                        (y > 0 && changed[i - width]) || (y < height - 1 && changed[i + width])
                if (!hasNeighbour) continue
                count++
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }

        val fraction = if (watchedCells == 0) 0f else count.toFloat() / watchedCells
        // Either most of the picture changed, or the whole scene jumped in brightness between two
        // frames (a light switched): both are a change of scene, not something moving in it.
        val jumped = abs(meanCur - previousMean) > BRIGHTNESS_JUMP
        previousMean = meanCur
        val global = fraction > GLOBAL_FRACTION || jumped

        // Background adapts slowly normally, quickly after a global change so it re-learns the scene.
        val alpha = if (global || settleFrames > 0) 0.5f else 0.04f
        for (i in 0 until n) {
            val cur = (luma[i].toInt() and 0xFF).toFloat()
            // Cells that are part of the moving object adapt very slowly so the object stays visible.
            val a = if (changed[i] && !global && settleFrames == 0) 0.005f else alpha
            background[i] += (cur - background[i]) * a
        }

        if (settleFrames > 0) {
            settleFrames--
            streak = 0
            return MotionResult(false, fraction, null, meanCur, global, spread)
        }
        if (global) {
            streak = 0
            settleFrames = SETTLE_FRAMES
            return MotionResult(false, fraction, null, meanCur, true, spread)
        }

        // Share of the picture that must change: 2.5% at the least sensitive, 0.15% at the most.
        val minFraction = 0.025f - (sensitivity - 1) * ((0.025f - 0.0015f) / 99f)
        val hit = count >= 2 && fraction >= minFraction
        streak = if (hit) streak + 1 else 0

        val region = if (hit && maxX >= 0) {
            NormRect(
                minX.toFloat() / width, minY.toFloat() / height,
                (maxX + 1).toFloat() / width, (maxY + 1).toFloat() / height,
            )
        } else null

        return MotionResult(streak >= REQUIRED_STREAK, fraction, region, meanCur, false, spread)
    }

    private companion object {
        const val GLOBAL_FRACTION = 0.6f
        const val BRIGHTNESS_JUMP = 18f
        const val REQUIRED_STREAK = 2
        const val SETTLE_FRAMES = 4
    }
}
