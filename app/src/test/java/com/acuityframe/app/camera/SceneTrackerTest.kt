package com.acuityframe.app.camera

import com.acuityframe.app.attention.AttentionLoop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SceneTrackerTest {
    @Test
    fun flatSceneCoversEveryPixelExactlyOnce() {
        val width = 35
        val height = 33
        val regions = SceneTracker().update(width, height) { _, _ -> 80 }

        assertEquals(16, regions.size)
        assertTrue(regions.all { it.observation.relevance > 0f })
        for (y in 0 until height) {
            for (x in 0 until width) {
                assertEquals(1, regions.count { (bounds) ->
                    x in bounds.left until bounds.right && y in bounds.top until bounds.bottom
                })
            }
        }
    }

    @Test
    fun attentionSelectsTextureWithoutAnObjectLabel() {
        val regions = SceneTracker().update(32, 32) { x, y ->
            if (x >= 24 && y >= 24 && (x + y) % 2 == 0) 240 else 40
        }

        val request = checkNotNull(AttentionLoop().observe(regions.map { it.observation }))
        val selected = regions.single { it.observation.trackId == request.trackId }
        assertEquals(RegionBounds(24, 24, 32, 32), selected.bounds)
    }

    @Test
    fun changedRegionInvalidatesPendingResultAndGetsReinspected() {
        val tracker = SceneTracker()
        val loop = AttentionLoop()
        val before = tracker.update(32, 32) { _, _ -> 40 }
        val previous = checkNotNull(loop.observe(before.map { it.observation }))

        val updated = tracker.update(32, 32) { x, y -> if (x < 8 && y < 8) 150 else 40 }
        val current = checkNotNull(loop.observe(updated.map { it.observation }))
        assertEquals(previous.trackId, current.trackId)
        assertNotEquals(previous.revision, current.revision)
        assertEquals(before[1].observation.revision, updated[1].observation.revision)
        assertFalse(loop.complete(previous, 1f))
        assertTrue(loop.complete(current, 0.8f))
    }

    @Test
    fun smallVariationsKeepRevisionButFrameSizeChangeResetsIt() {
        val tracker = SceneTracker()
        val original = tracker.update(32, 32) { _, _ -> 80 }
        val similar = tracker.update(32, 32) { _, _ -> 85 }
        assertEquals(original.map { it.observation.revision }, similar.map { it.observation.revision })

        val resized = tracker.update(33, 32) { _, _ -> 85 }
        assertEquals(original.first().observation.trackId, resized.first().observation.trackId)
        assertNotEquals(original.first().observation.revision, resized.first().observation.revision)
    }
}
