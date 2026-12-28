package com.acuityframe.app.burst

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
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
    fun colorFitRestoresHuesDespiteDifferentBrightness() {
        val truth = floatArrayOf(1.6f, -0.4f, -0.2f, -0.3f, 1.5f, -0.2f, 0f, -0.5f, 1.5f)
        val random = Random(3)
        val seen = FloatArray(3000) { 0.2f + 0.3f * random.nextFloat() }
        fun hue(colors: FloatArray, i: Int, matrix: FloatArray): List<Float> {
            val out = List(3) { row -> (0..2).map { matrix[row * 3 + it] * colors[i + it] }.sum() }
            return out.map { it / out.sum() }
        }
        val wanted = FloatArray(seen.size)
        for (i in seen.indices step 3) {
            val brightness = 0.1f + 0.7f * random.nextFloat()
            hue(seen, i, truth).forEachIndexed { channel, value -> wanted[i + channel] = value * brightness }
        }
        val fit = fitColor(seen, wanted)
        val errors = (seen.indices step 3).flatMap { i -> hue(seen, i, fit).zip(hue(seen, i, truth)) { a, b -> abs(a - b) } }
        assertTrue("average hue error ${errors.average()}", errors.average() < 0.01)

        val unchanged = fitColor(FloatArray(3), FloatArray(3))
        assertArrayEquals(floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f), unchanged, 1e-6f)
    }

    @Test
    fun colorFitKeepsSmallRedObjectsRed() {
        // Mostly gray, with one orange-looking sample in 500 that the phone shows as red.
        val seen = FloatArray(3000) { 0.3f }
        val wanted = FloatArray(3000) { 0.3f }
        for (i in 0 until 3000 step 1500) {
            floatArrayOf(0.36f, 0.07f, 0.02f).copyInto(seen, i)
            floatArrayOf(0.37f, 0.016f, 0.012f).copyInto(wanted, i)
        }
        val fit = fitColor(seen, wanted)
        fun green(r: Float, g: Float, b: Float) = fit[3] * r + fit[4] * g + fit[5] * b
        assertTrue("green in red ${green(0.36f, 0.07f, 0.02f)}", green(0.36f, 0.07f, 0.02f) < 0.045f)
        assertEquals(0.3f, green(0.3f, 0.3f, 0.3f), 0.003f)
        assertTrue("green in blue ${green(0.1f, 0.2f, 0.6f)}", green(0.1f, 0.2f, 0.6f) < 0.23f)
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
