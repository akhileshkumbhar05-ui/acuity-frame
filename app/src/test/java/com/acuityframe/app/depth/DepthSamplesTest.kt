package com.acuityframe.app.depth

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DepthSamplesTest {
    @Test
    fun readsDistanceAtReticleThroughPaddedRows() {
        val pixels = ByteBuffer.allocate(4 + 8 * 24).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until 8) {
            for (x in 0 until 8) {
                pixels.putShort(4 + y * 24 + x * 2, if (x < 4) 900 else 2500)
            }
        }
        pixels.position(4)
        assertEquals(900, medianDepthMillimeters(pixels, 8, 8, 24, 2, 0.25f, 0.5f))
        assertEquals(2500, medianDepthMillimeters(pixels, 8, 8, 24, 2, 0.75f, 0.5f))
        assertEquals(4, pixels.position())
    }

    @Test
    fun ignoresHolesAndIsolatedOutliers() {
        val pixels = ByteBuffer.allocate(50).order(ByteOrder.LITTLE_ENDIAN)
        repeat(25) { index ->
            val value = when (index) {
                0, 7, 14 -> 0
                16 -> 8000
                else -> 1250
            }
            pixels.putShort(index * 2, value.toShort())
        }
        assertEquals(1250, medianDepthMillimeters(pixels, 5, 5, 10, 2, 0.5f, 0.5f))
    }

    @Test
    fun reportsUnavailableWithoutEnoughValidDepthOrOutsideTheImage() {
        val pixels = ByteBuffer.allocate(50).order(ByteOrder.LITTLE_ENDIAN)
        repeat(4) { pixels.putShort(it * 2, 1000) }
        assertNull(medianDepthMillimeters(pixels, 5, 5, 10, 2, 0.5f, 0.5f))
        assertNull(medianDepthMillimeters(pixels, 5, 5, 10, 2, 1f, 0.5f))
    }
}
