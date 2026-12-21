package com.acuityframe.app.camera

/** Stabilizes the preview indicator independently of the inspection schedule. */
internal class AttentionHighlight {
    private var visibleId: String? = null
    private var shownAt = 0L
    private var lastRequestAt = 0L
    private var challenger: SceneRegion? = null

    fun update(now: Long, regions: List<SceneRegion>, requested: SceneRegion?): RegionBounds? {
        val visible = if (now - lastRequestAt < IDLE_TIMEOUT_MS) {
            regions.firstOrNull { it.observation.trackId == visibleId }
        } else {
            null
        }
        if (requested != null) lastRequestAt = now
        if (visible == null) return show(requested, now)

        val queued = challenger?.observation?.let { pending ->
            regions.firstOrNull {
                it.observation.trackId == pending.trackId && it.observation.revision == pending.revision
            }
        }
        val incoming = requested?.takeUnless { it.observation.trackId == visibleId }
        val stronger = listOfNotNull(queued, incoming).maxByOrNull { it.observation.relevance }
            ?.takeIf { it.observation.relevance >= visible.observation.relevance + SWITCH_MARGIN }
        challenger = stronger
        if (stronger != null && now - shownAt >= MINIMUM_HOLD_MS) return show(stronger, now)
        return visible.bounds
    }

    private fun show(region: SceneRegion?, now: Long): RegionBounds? {
        visibleId = region?.observation?.trackId
        shownAt = now
        challenger = null
        return region?.bounds
    }

    private companion object {
        const val MINIMUM_HOLD_MS = 750L
        const val IDLE_TIMEOUT_MS = 1250L
        const val SWITCH_MARGIN = 0.12f
    }
}
