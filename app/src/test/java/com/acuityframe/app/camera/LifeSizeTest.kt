package com.acuityframe.app.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class LifeSizeTest {
    @Test
    fun aRulerInTheSceneMatchesARulerOnTheScreen() {
        // A 100 mm object 1500 mm from the eyes covers this much of a screen 350 mm from them.
        val onScreenMm = 100.0 * 350 / 1500
        // The camera sits at the screen, 1150 mm from the object. Focal length equals sensor width, 2400 px shown.
        val unzoomedMm = 100.0 / 1150 * 2400 / 16
        val zoom = lifeSizeZoom(pixelsPerDegree(6f, 6f, 2400), 16.0, 350)
        assertEquals(onScreenMm, unzoomedMm * zoom, 0.01)
    }
}
