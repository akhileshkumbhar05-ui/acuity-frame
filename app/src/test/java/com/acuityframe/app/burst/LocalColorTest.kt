package com.acuityframe.app.burst

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.roundToInt

class LocalColorTest {
    private val width = 256
    private val height = 192
    private val random = Random(5)
    private val shades = IntArray(1000) { 60 + random.nextInt(100) }

    private fun rgb(r: Float, g: Float, b: Float) = (255 shl 24) or (r.roundToInt() shl 16) or (g.roundToInt() shl 8) or b.roundToInt()
    private fun channels(pixel: Int) = listOf(pixel shr 16 and 255, pixel shr 8 and 255, pixel and 255)
    private fun isMouth(x: Int, y: Int) = x in 120 until 144 && y in 90 until 104

    /** Gray patches with a small orange mouth. [corrected] darkens the left, brightens the right and makes the mouth red. */
    private fun scene(x: Int, y: Int, corrected: Boolean): Int {
        if (isMouth(x, y)) return if (corrected) rgb(140f, 32f, 29f) else rgb(144f, 73f, 41f)
        val shade = shades[(y + 40) / 13 * 30 + (x + 40) / 13] * if (corrected) 0.8f + 0.5f * x / width else 1f
        return rgb(shade, shade, shade)
    }

    @Test
    fun everyAreaGetsItsOwnCorrectionDespiteHandShake() {
        val seen = IntArray(width * height) { scene(it % width, it / width, false) }
        val wanted = IntArray(width * height) { scene(it % width - 5, it / width - 3, true) }
        val result = seen.copyOf().also { LocalColor(seen, wanted, width, height).apply(it, 0, width, height) }

        fun error(pixels: IntArray) = (16 until height - 16).flatMap { y ->
            (16 until width - 16).filter { !isMouth(it, y) }.map { x ->
                abs(channels(pixels[y * width + x])[1] - channels(scene(x, y, true))[1])
            }
        }.average()
        assertTrue("gray error ${error(seen)} to ${error(result)}", error(result) < 2.5 && error(seen) > 10)
        val mouth = channels(result[97 * width + 132])
        assertTrue("mouth $mouth", mouth[1] < 45 && mouth[0] > 125)
    }

    @Test
    fun fullSizeRowsMatchTheSmallCopy() {
        val seen = IntArray(width * height) { scene(it % width, it / width, false) }
        val full = IntArray(seen.size * 4) { seen[it / (2 * width) / 2 * width + it % (2 * width) / 2] }
        val small = shrink(2 * width, 2 * height, width, height) { top, count ->
            full.copyOfRange(top * 2 * width, (top + count) * 2 * width)
        }
        assertTrue(seen.contentEquals(small))

        // Nothing to correct must mean nothing changes, whichever strip a row belongs to.
        val local = LocalColor(seen, seen, width, height)
        val strip = full.copyOfRange(100 * 2 * width, 140 * 2 * width).also { local.apply(it, 100, 2 * width, 2 * height) }
        assertTrue(strip.contentEquals(full.copyOfRange(100 * 2 * width, 140 * 2 * width)))
    }
}
