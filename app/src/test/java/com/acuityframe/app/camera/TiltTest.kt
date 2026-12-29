package com.acuityframe.app.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class TiltTest {
    @Test
    fun choosesTheNearestQuarterTurn() {
        for ((degrees, turn) in listOf(0 to 0, 44 to 0, 50 to 90, 95 to 90, 180 to 180, 260 to 270, 316 to 0, 359 to 0)) {
            assertEquals("$degrees", turn, nearestTurn(degrees))
        }
    }
}
