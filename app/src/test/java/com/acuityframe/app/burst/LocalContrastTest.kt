package com.acuityframe.app.burst

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalContrastTest {
    private val width = 384
    private val height = 128

    /** Fine stripes of a different strength in each third of the picture. */
    private fun stripes(left: Int, middle: Int, right: Int) = IntArray(width * height) { i ->
        val strength = listOf(left, middle, right)[i % width / 128]
        (255 shl 24) or ((150 + if (i % width / 2 % 2 == 0) strength else -strength) * 0x10101)
    }

    @Test
    fun strengthensOnlyWhatTheOtherPhotoShowsMoreClearly() {
        // Faint print, flat wall with a little grain, and detail that only the burst caught.
        val seen = stripes(10, 1, 20)
        val result = seen.copyOf().also {
            LocalContrast(seen, stripes(25, 0, 5), width, height).apply(it, 0, width, height)
        }
        fun strength(pixels: IntArray, from: Int) =
            (from until from + 32).map { pixels[64 * width + it] and 255 }.let { it.max() - it.min() } / 2
        assertTrue("print ${strength(result, 48)}", strength(result, 48) in 23..27)
        for (from in listOf(176, 304)) {
            val range = 64 * width + from until 64 * width + from + 32
            assertArrayEquals(seen.sliceArray(range), result.sliceArray(range))
        }
    }
}
