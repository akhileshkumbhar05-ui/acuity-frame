package com.acuityframe.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthFocusMapTest {
    @Test
    fun narrowsFocusNearADepthBoundary() {
        val map = checkNotNull(DepthFocusMap.from(twoPlanes(10f, 80f), SIDE, SIDE))
        assertTrue(map.meteringSize(0.47f, 0.5f) < DepthFocusMap.DEFAULT_SIZE)
        assertTrue(map.meteringSize(0.53f, 0.5f) < DepthFocusMap.DEFAULT_SIZE)
        assertEquals(DepthFocusMap.DEFAULT_SIZE, map.meteringSize(0.3f, 0.5f))
        assertEquals(DepthFocusMap.DEFAULT_SIZE, map.meteringSize(1f, 1f))
    }

    @Test
    fun handlesRelativeDepthScaleChanges() {
        val first = checkNotNull(DepthFocusMap.from(twoPlanes(10f, 80f), SIDE, SIDE))
        val second = checkNotNull(DepthFocusMap.from(twoPlanes(125f, 475f), SIDE, SIDE))
        assertEquals(first.meteringSize(0.53f, 0.5f), second.meteringSize(0.53f, 0.5f))
    }

    @Test
    fun ignoresFlatAndInvalidEstimates() {
        assertNull(DepthFocusMap.from(FloatArray(SIDE * SIDE) { 100f }, SIDE, SIDE))
        assertNull(DepthFocusMap.from(FloatArray(SIDE * SIDE) { Float.NaN }, SIDE, SIDE))
        assertNull(DepthFocusMap.from(FloatArray(SIDE * SIDE - 1), SIDE, SIDE))
    }

    private fun twoPlanes(far: Float, near: Float): FloatArray =
        FloatArray(SIDE * SIDE) { if (it % SIDE < SIDE / 2) far else near }

    private companion object {
        const val SIDE = 64
    }
}
