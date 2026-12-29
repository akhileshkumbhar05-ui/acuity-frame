package com.acuityframe.app.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class CameraReportTest {
    @Test
    fun centerSharpnessScalesWithOutputWidth() {
        // Focal length equal to sensor width: 4000 px * tan(1 degree) = 69.82.
        assertEquals(69.82, pixelsPerDegree(6f, 6f, 4000), 0.01)
        assertEquals(139.64, pixelsPerDegree(6f, 6f, 8000), 0.01)
    }

    @Test
    fun heatLeavesOutWhatThePhoneDoesNotKnow() {
        assertEquals("Heat: battery 31.4 °C, slowed down: no, 62% of the severe limit", heat(314, 0, 0.62f))
        assertEquals("Heat: battery unknown", heat(0, null, Float.NaN))
    }
}
