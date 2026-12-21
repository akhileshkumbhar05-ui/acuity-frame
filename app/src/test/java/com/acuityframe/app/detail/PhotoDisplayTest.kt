package com.acuityframe.app.detail

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoDisplayTest {
    @Test
    fun fitRetainsTheWholePhotoAspectRatio() {
        assertEquals(PixelSize(1080, 810), PixelSize(4000, 3000).fitWithin(PixelSize(1080, 2400)))
        assertEquals(PixelSize(640, 480), PixelSize(640, 480).fitWithin(PixelSize(1080, 2400)))
    }

    @Test
    fun areaSamplingKeepsThinStrokesAndNonIntegerPixelCoverage() {
        val stroke = intArrayOf(gray(255), gray(0), gray(255), gray(255))
        val reduced = areaResample(PixelSize(4, 1), PixelSize(2, 1)) { _, row -> stroke.copyInto(row) }
        assertArrayEquals(intArrayOf(gray(128), gray(255)), reduced)

        val fractional = intArrayOf(gray(0), gray(30), gray(150))
        val resampled = areaResample(PixelSize(1, 3), PixelSize(1, 2)) { y, row -> row[0] = fractional[y] }
        assertArrayEquals(intArrayOf(gray(10), gray(110)), resampled)
    }

    @Test
    fun clarityStrengthensAStrokeButKeepsFlatAreasUntouched() {
        val flat = IntArray(25) { gray(180) }
        val raster = flat.copyOf().apply { this[12] = gray(122) }
        clarifyEdges(flat, PixelSize(5, 5))
        clarifyEdges(raster, PixelSize(5, 5))

        assertArrayEquals(IntArray(25) { gray(180) }, flat)
        assertEquals(gray(104), raster[12])
        assertEquals(gray(180), raster[0])
        assertTrue((raster[11] and 255) > 180)
    }

    private fun gray(value: Int) = (255 shl 24) or (value * 0x010101)
}
