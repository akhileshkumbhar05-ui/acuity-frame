package com.acuityframe.app.camera

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveDetailTest {
    @Test
    fun theBundledWeightsFit() {
        val weights = LiveDetail.read(File("src/main/assets/live-detail.bin").readBytes())
        assertTrue(weights.all { it.isFinite() })
        assertEquals(List(LiveDetail.LAYERS) { LiveDetail.FEATURES / 4 } + 1, LiveDetail.shaders(weights).map { it.size })
    }

    @Test
    fun aWeightReachesItsPixelAndColor() {
        val weights = LiveDetail.read(File("src/main/assets/live-detail.bin").readBytes())
        // Of the second value: its offset, then red, green and blue of the top left pixel.
        val second = 28
        weights[second + 2] = 0.625f
        val line = LiveDetail.shaders(weights).first().single().lines().single { "vec2(-1.0, 1.0)" in it }
        assertEquals("0.625", line.substringAfter("mat4(").split(", ")[5])
    }
}
