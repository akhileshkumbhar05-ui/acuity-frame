package com.acuityframe.app.camera

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FullSensorTest {
    private val side = 512
    private val random = Random(7)
    private val noise = FloatArray(side * side) { random.nextGaussian().toFloat() }

    /** Averages neighbours, as noise reduction and color interpolation do. */
    private fun soften(pixels: FloatArray) = FloatArray(side * side) { i ->
        val right = if (i % side < side - 1) i + 1 else i
        val below = if (i / side < side - 1) side else 0
        (2 * pixels[i] + pixels[right] + pixels[i + below]) / 4
    }

    @Test
    fun enlargedPhotoIsToldApartFromFullSensorPhoto() {
        val enlarged = fineDetail(enlargeCenter(soften(noise), side), side)
        val real = fineDetail(soften(noise), side)
        assertTrue("enlarged $enlarged, real $real", real > 2 * enlarged)
        assertTrue(verdict(4.0, real, enlarged).startsWith("REAL"))
        assertTrue(verdict(1.0, enlarged, enlarged).contains("ENLARGED"))
        assertTrue(verdict(null, real, enlarged).startsWith("UNCLEAR"))
        assertEquals(0.0, fineDetail(FloatArray(side * side), side), 0.0)
    }

    @Test
    fun findsOnlyLargerPhotoSizes() {
        val normal = 4096L * 3072
        val table = intArrayOf(0x20, 9000, 9000, 0, 0x21, 4096, 3072, 0, 0x21, 8192, 6144, 0, 0x23, 9999, 9999, 1)
        assertEquals(8192 to 6144, largestPhotoSize(table, normal))
        assertNull(largestPhotoSize(table.copyOf(8), normal))
    }
}
