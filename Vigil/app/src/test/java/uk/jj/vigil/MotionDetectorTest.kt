// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uk.jj.vigil.camera.detect.MotionDetector
import uk.jj.vigil.core.NormRect
import kotlin.random.Random

class MotionDetectorTest {

    private val w = 96
    private val h = 54

    /** A textured, static scene with a little sensor noise. */
    private fun scene(seed: Int, brightness: Int = 0, noise: Int = 2): ByteArray {
        val rnd = Random(seed)
        return ByteArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val base = 90 + (x * 37 + y * 53) % 60
            (base + brightness + rnd.nextInt(-noise, noise + 1)).coerceIn(0, 255).toByte()
        }
    }

    private fun withBlock(frame: ByteArray, x0: Int, y0: Int, bw: Int, bh: Int, value: Int): ByteArray {
        val out = frame.copyOf()
        for (y in y0 until (y0 + bh).coerceAtMost(h)) for (x in x0 until (x0 + bw).coerceAtMost(w)) out[y * w + x] = value.toByte()
        return out
    }

    private fun settle(d: MotionDetector, frames: Int = 12) {
        for (i in 0 until frames) d.process(scene(i))
    }

    @Test
    fun staticSceneWithNoiseIsNotMotion() {
        val d = MotionDetector(w, h)
        settle(d)
        for (i in 100 until 160) assertFalse(d.process(scene(i)).moving)
    }

    @Test
    fun movingObjectIsDetectedAndLocated() {
        val d = MotionDetector(w, h)
        settle(d)
        var moving = false
        var last = d.process(scene(50))
        for (step in 0 until 6) {
            last = d.process(withBlock(scene(60 + step), 20 + step * 3, 20, 10, 14, 250))
            moving = moving || last.moving
        }
        assertTrue(moving)
        val region = last.region
        assertNotNull(region)
        assertTrue(region!!.left in 0.2f..0.6f)
        assertTrue(region.top in 0.25f..0.5f)
    }

    @Test
    fun singleFrameGlitchIsIgnored() {
        val d = MotionDetector(w, h)
        settle(d)
        assertFalse(d.process(withBlock(scene(70), 40, 20, 10, 10, 250)).moving)
        assertFalse(d.process(scene(71)).moving)
    }

    @Test
    fun overallBrightnessChangeIsNotMotion() {
        val d = MotionDetector(w, h)
        settle(d)
        for (i in 0 until 10) assertFalse(d.process(scene(200 + i, brightness = 25)).moving)
    }

    @Test
    fun lightsSwitchingIsReportedAsGlobalChangeNotMotion() {
        val d = MotionDetector(w, h)
        settle(d)
        val dark = ByteArray(w * h) { 8 }
        val first = d.process(dark)
        assertTrue(first.globalChange)
        assertFalse(first.moving)
        for (i in 0 until 10) assertFalse(d.process(dark).moving)
        assertTrue(d.process(dark).meanLuma < 20f)
    }

    @Test
    fun maskedAreaIsIgnored() {
        val d = MotionDetector(w, h)
        d.setIgnoredAreas(listOf(NormRect(0f, 0f, 0.5f, 1f)))
        settle(d)
        for (step in 0 until 6) {
            assertFalse(d.process(withBlock(scene(80 + step), 5 + step * 2, 20, 10, 14, 250)).moving)
        }
        var moving = false
        for (step in 0 until 6) {
            moving = moving || d.process(withBlock(scene(90 + step), 60 + step * 2, 20, 10, 14, 250)).moving
        }
        assertTrue(moving)
    }

    @Test
    fun lowSensitivityIgnoresSmallMovementThatHighSensitivityCatches() {
        fun run(sensitivity: Int): Boolean {
            val d = MotionDetector(w, h)
            d.sensitivity = sensitivity
            settle(d)
            var moving = false
            for (step in 0 until 6) moving = moving || d.process(withBlock(scene(300 + step), 30 + step, 30, 3, 3, 250)).moving
            return moving
        }
        assertFalse(run(1))
        assertTrue(run(100))
    }

    @Test
    fun resetForgetsTheBackground() {
        val d = MotionDetector(w, h)
        settle(d)
        d.reset()
        val r = d.process(ByteArray(w * h) { 200.toByte() })
        assertFalse(r.moving)
        assertEquals(0f, r.fraction, 0f)
    }
}
