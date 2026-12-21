package com.acuityframe.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class FaceTrackerTest {
    private val left = FaceBounds(0.1f, 0.2f, 0.3f, 0.5f)
    private val right = FaceBounds(0.6f, 0.2f, 0.8f, 0.5f)

    @Test
    fun matchesByPositionWhenDetectorReordersFaces() {
        val tracker = FaceTracker()
        val original = tracker.update(listOf(left, right))
        val reordered = tracker.update(listOf(right, left))
        assertEquals(original.map { it.id }.reversed(), reordered.map { it.id })
    }

    @Test
    fun cumulativeMotionChangesRevisionAndDisappearanceEndsTrack() {
        val tracker = FaceTracker()
        val original = tracker.update(listOf(left)).single()
        val smallMove = tracker.update(listOf(left.copy(left = 0.14f, right = 0.34f))).single()
        assertEquals(original.id, smallMove.id)
        assertEquals(original.revision, smallMove.revision)

        val largerMove = tracker.update(listOf(left.copy(left = 0.18f, right = 0.38f))).single()
        assertEquals(original.id, largerMove.id)
        assertEquals(original.revision + 1, largerMove.revision)

        tracker.update(emptyList())
        assertNotEquals(original.id, tracker.update(listOf(left)).single().id)
    }
}
