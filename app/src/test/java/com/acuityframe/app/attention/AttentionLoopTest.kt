package com.acuityframe.app.attention

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AttentionLoopTest {
    private val face = RegionObservation("face", revision = 1, relevance = 1f, previewConfidence = 0.3f)
    private val hands = RegionObservation("hands", revision = 1, relevance = 0.5f, previewConfidence = 0.2f)

    @Test
    fun inspectionUpdatesConfidenceAndMovesAttentionToAnotherTrack() {
        val loop = AttentionLoop()
        val request = checkNotNull(loop.observe(listOf(hands, face)))
        assertEquals("face", request.trackId)
        assertNull(loop.observe(listOf(face, hands)))
        assertTrue(loop.complete(request, 0.85f))
        assertEquals(0.85f, loop.confidenceFor("face") ?: error("Missing face"), 0f)

        val next = checkNotNull(loop.observe(listOf(face, hands)))
        assertEquals("hands", next.trackId)
        assertTrue(loop.complete(next, 0.1f))
        assertEquals(0.2f, loop.confidenceFor("hands") ?: error("Missing hands"), 0f)
        assertNull(loop.observe(listOf(face, hands)))
    }

    @Test
    fun revisionChangeInvalidatesOldEvidenceAndOutstandingResult() {
        val loop = AttentionLoop()
        val old = checkNotNull(loop.observe(listOf(face)))
        val updated = face.copy(revision = 2, previewConfidence = 0.2f)
        val current = checkNotNull(loop.observe(listOf(updated)))

        assertEquals(2L, current.revision)
        assertFalse(loop.complete(old, 1f))
        assertTrue(loop.complete(current, 0.9f))
        assertEquals(0.9f, loop.confidenceFor("face") ?: error("Missing face"), 0f)

        val changedAgain = updated.copy(revision = 3)
        assertEquals(3L, loop.observe(listOf(changedAgain))?.revision ?: error("Missing request"))
        assertEquals(0.2f, loop.confidenceFor("face") ?: error("Missing face"), 0f)
    }

    @Test
    fun disappearingTrackDropsItsMemoryAndOldRequest() {
        val loop = AttentionLoop()
        val before = checkNotNull(loop.observe(listOf(face)))
        assertNull(loop.observe(emptyList()))
        assertNull(loop.confidenceFor("face"))

        val after = checkNotNull(loop.observe(listOf(face)))
        assertFalse(loop.complete(before, 1f))
        assertTrue(loop.complete(after, 0.6f))
    }

    @Test
    fun failedInspectionCanBeRetriedAndPolicyCanChooseToHold() {
        val loop = AttentionLoop()
        assertTrue(loop.complete(checkNotNull(loop.observe(listOf(face))), null))
        assertEquals("face", loop.observe(listOf(face))?.trackId)

        val holding = AttentionLoop(AttentionPolicy { null })
        assertNull(holding.observe(listOf(face)))
    }
}
