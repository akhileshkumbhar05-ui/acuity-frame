package com.acuityframe.app.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class LifeSizeTest {
    @Test
    fun aRulerInTheSceneMatchesARulerOnTheScreen() {
        for (cameraToRuler in listOf(500.0, 1150.0, 4000.0)) {
            // The eyes are 350 mm behind a screen with 16 pixels per mm.
            val onScreenMm = 100.0 * 350 / (cameraToRuler + 350)
            // Focal length equals sensor width, 2400 px shown.
            val unzoomedMm = 100.0 / cameraToRuler * 2400 / 16
            val zoom = lifeSizeZoom(pixelsPerDegree(6f, 6f, 2400), 16.0, cameraToRuler)
            assertEquals(onScreenMm, unzoomedMm * zoom, 0.01)
        }
    }
}
