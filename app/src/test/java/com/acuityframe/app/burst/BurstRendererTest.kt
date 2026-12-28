package com.acuityframe.app.burst

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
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
        val print = ripple(20, 20).also { sharpen(it, width) }
        val middle = print.slice(width * 8 until width * 12).map { it and 255 }
        assertTrue("range ${middle.min()} to ${middle.max()}", middle.max() - middle.min() in 60..120)

        val noise = ripple(1, 20)
        assertArrayEquals(noise, noise.copyOf().also { sharpen(it, width) })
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
    fun stripsJoinWithoutSeams() {
        val whole = ripple(20, 40)
        val lower = whole.copyOfRange(18 * width, whole.size).also { sharpen(it, width) }
        sharpen(whole, width)
        // The strip's first two rows are neighbors only, and the app discards them.
        assertArrayEquals(whole.copyOfRange(20 * width, whole.size), lower.copyOfRange(2 * width, lower.size))
    }
}
