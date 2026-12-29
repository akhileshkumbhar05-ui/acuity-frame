package com.acuityframe.app.burst

import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertTrue
import org.junit.Test

class WholeSceneTest {
    @Test
    fun findsTheHandMovementBetweenTwoPhotos() {
        val random = Random(3)
        val coarse = Plane(90, 160, FloatArray(90 * 160) { random.nextFloat() })
        fun light(x: Float, y: Float) = coarse.at(x / 6 + 8, y / 6 + 8)
        val turn = 0.008f
        val detail = Plane(320, 640, FloatArray(320 * 640) { light((it % 320).toFloat(), (it / 320).toFloat()) })
        // The same thing turned a little and 21 pixels across, 13 up, with something else in one corner.
        val scene = Plane(320, 640, FloatArray(320 * 640) {
            val x = it % 320 - 21f
            val y = it / 320 + 13f
            if (it % 320 < 90 && it / 320 < 160) 0.5f
            else light(cos(turn) * x + sin(turn) * y, -sin(turn) * x + cos(turn) * y)
        })
        val found = findPlacement(detail, scene)
        for ((x, y) in listOf(0f to 0f, 319f to 0f, 160f to 320f, 0f to 639f, 319f to 639f)) {
            val offX = found.mapX(x, y) - (cos(turn) * x - sin(turn) * y + 21)
            val offY = found.mapY(x, y) - (sin(turn) * x + cos(turn) * y - 13)
            assertTrue("$offX $offY at $x $y", abs(offX) < 0.7f && abs(offY) < 0.7f)
        }
    }
}
