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
}
