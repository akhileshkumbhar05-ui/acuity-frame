package com.acuityframe.app.camera

import com.acuityframe.app.attention.RegionObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AttentionHighlightTest {
    private val first = SceneRegion(RegionBounds(0, 0, 10, 10), RegionObservation("left", 1, 0.4f, 0.2f))
    private val similar = SceneRegion(RegionBounds(10, 0, 20, 10), RegionObservation("right", 1, 0.45f, 0.2f))
    private val stronger = similar.copy(observation = similar.observation.copy(revision = 2, relevance = 0.8f))

    @Test
    fun similarRequestsDoNotMoveTheIndicator() {
        val highlight = AttentionHighlight()
        val regions = listOf(first, similar)
        assertEquals(first.bounds, highlight.update(0, regions, first))
        assertEquals(first.bounds, highlight.update(250, regions, similar))
        assertEquals(first.bounds, highlight.update(1000, regions, similar))
    }

    @Test
    fun strongerRequestWaitsForHoldAndCanMoveWithoutAnotherRequest() {
        val highlight = AttentionHighlight()
        val regions = listOf(first, stronger)
        assertEquals(first.bounds, highlight.update(0, regions, first))
        assertEquals(first.bounds, highlight.update(250, regions, stronger))
        assertEquals(first.bounds, highlight.update(749, regions, null))
        assertEquals(stronger.bounds, highlight.update(750, regions, null))
    }

    @Test
    fun changedChallengerLosesItsQueuedHighlight() {
        val highlight = AttentionHighlight()
        val regions = listOf(first, stronger)
        highlight.update(0, regions, first)
        highlight.update(250, regions, stronger)
        val revised = stronger.copy(observation = stronger.observation.copy(revision = 3))
        assertEquals(first.bounds, highlight.update(750, listOf(first, revised), null))
    }

    @Test
    fun indicatorClearsAfterInactivityOrWhenTheRegionDisappears() {
        val highlight = AttentionHighlight()
        val regions = listOf(first, similar)
        assertEquals(first.bounds, highlight.update(0, regions, first))
        assertEquals(first.bounds, highlight.update(1249, regions, null))
        assertNull(highlight.update(1250, regions, null))
        assertEquals(similar.bounds, highlight.update(1500, regions, similar))
        assertNull(highlight.update(1600, listOf(first), null))
    }
}
