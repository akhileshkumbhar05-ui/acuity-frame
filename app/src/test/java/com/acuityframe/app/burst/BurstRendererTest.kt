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
    fun thinPrintOnAWhiteLabelStaysVisible() {
        // Like a phone's curve: everything above a quarter of full light is squeezed into the last few steps.
        val tone = IntArray(1 shl 14) { if (it < 4096) it * 240 / 4096 else 240 + (it - 4096) * 15 / 12288 }
        // A darker board, then a label with a gray stroke and a red one, each two pixels wide.
        fun light(x: Int, channel: Int) = when {
            x < 220 -> 1500
            x in 255..256 || x in 270..271 && channel > 0 -> 6000
            else -> 10000
        }
        val levels = ShortArray(300 * 40 * 3) { light(it / 3 % 300, it % 3).toShort() }
        val kept = keepPalePrint(levels, 300, FloatArray(300 * 40) { 50f }, List(3) { tone }, 1)
        fun kept(x: Int, channel: Int) = kept[(20 * 300 + x) * 3 + channel].toInt() and 255
        assertTrue("gray ${kept(255, 1)} ${kept(256, 1)}", (0..2).all { kept(255, it) in 60..180 && kept(256, it) in 60..180 })
        assertTrue("red ${kept(270, 0)} ${kept(270, 1)}", kept(270, 0) == 255 && kept(270, 1) < 180)
        // Paper, the board and the edge between them stay as they are.
        for (x in listOf(5, 218, 219, 220, 221, 240, 263, 290)) for (c in 0..2) assertTrue("$x: ${kept(x, c)}", kept(x, c) >= 250)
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
