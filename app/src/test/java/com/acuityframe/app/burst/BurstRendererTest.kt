package com.acuityframe.app.burst

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

class BurstRendererTest {
    private val width = 48

    private fun gray(level: Int) = (255 shl 24) or (level * 0x10101)

    /** A diagonal ripple about as fine as small print. */
    private fun ripple(strength: Int, height: Int) = IntArray(width * height) { i ->
        gray((128 + strength * sin(2 * PI * (i % width + i / width) / 6)).roundToInt())
    }

    @Test
    fun strengthensFinePrintButNotNoise() {
        fun range(pixels: IntArray) = pixels.slice(width * 8 until width * 12).map { it and 255 }.let { it.max() - it.min() }
        fun sharpened(strength: Int, noise: Float) = range(ripple(strength, 20).also { sharpen(it, width, FloatArray(it.size) { noise }) })
        assertTrue("print ${sharpened(20, 1f)}", sharpened(20, 1f) in 60..120)
        // The same faint differences are print where the camera is sure and grain where it is not.
        assertTrue("faint print ${sharpened(5, 0.3f)}", sharpened(5, 0.3f) >= 16)
        val random = Random(1)
        val grain = IntArray(width * 40) { gray((128 + 4 * random.nextGaussian()).roundToInt()) }
        fun spread(pixels: IntArray) = pixels.slice(width * 3 until width * 37).map { ((it and 255) - 128.0).pow(2) }.average().pow(0.5)
        val calmed = grain.copyOf().also { sharpen(it, width, FloatArray(it.size) { 4f }) }
        assertTrue("grain ${spread(grain)} to ${spread(calmed)}", spread(calmed) < 0.9 * spread(grain))
    }

    @Test
    fun toneFollowsThePhonesPhoto() {
        // The phone shows twice the light, so every level should end up where double that level sits in sRGB.
        val seen = IntArray(1 shl 14) { if (it in 200 until 8000) 1 else 0 }
        fun srgb(linear: Double) = 255 * (1.055 * linear.pow(1 / 2.4) - 0.055)
        val wanted = IntArray(256)
        for (level in 200 until 8000) wanted[srgb(level * 2 / 16383.0).roundToInt()]++
        val tone = matchTone(seen, wanted)
        for (level in 600..7000 step 100) assertEquals(srgb(level * 2 / 16383.0), tone[level].toDouble(), 3.0)
        assertTrue(tone.asList().zipWithNext().all { (darker, lighter) -> darker <= lighter })
    }

    @Test
    fun palePrintOnAWhiteLabelStaysVisible() {
        // Like a phone's curve: everything above a quarter of full light is squeezed into the last few steps.
        val tone = IntArray(1 shl 14) { if (it < 4096) it * 240 / 4096 else 240 + (it - 4096) * 15 / 12288 }
        val label = 10000
        fun shown(ratio: Float) = (label * ratio).toInt().let { tone[it] * highlightDetail(ratio, it, tone, highlightShare(ratio, it, tone)) }
        assertEquals(tone[label].toFloat(), shown(1f), 0.1f)
        assertTrue("print ${shown(0.7f)} on ${shown(1f)}", shown(0.7f) in 170f..200f)
        // A red stroke keeps its red light and loses the rest.
        val share = highlightShare(0.4f, 4000, tone)
        assertTrue(highlightDetail(0.98f, 9800, tone, share) > 0.95f && highlightDetail(0.4f, 4000, tone, share) < 0.6f)
        // Areas in the middle tones already show their contrast, and noise can make dark pixels negative.
        assertEquals(0f, highlightShare(0.7f, 2000, tone), 0f)
        assertEquals(0f, highlightShare(-0.1f, 0, tone), 0f)
    }

    @Test
    fun burstFramesAreDarkerWithoutLosingLightWherePossible() {
        assertEquals(400 to 20_000_000L, burstExposure(1200, 20_000_000, 100))
        assertEquals(100 to 5_000_000L, burstExposure(150, 10_000_000, 100))
    }

    @Test
    fun stripsJoinWithoutSeams() {
        val whole = ripple(20, 40)
        val lower = whole.copyOfRange(18 * width, whole.size).also { sharpen(it, width, FloatArray(it.size) { 1f }) }
        sharpen(whole, width, FloatArray(whole.size) { 1f })
        // The strip's first two rows are neighbors only, and the app discards them.
        assertArrayEquals(whole.copyOfRange(20 * width, whole.size), lower.copyOfRange(2 * width, lower.size))
    }
}
