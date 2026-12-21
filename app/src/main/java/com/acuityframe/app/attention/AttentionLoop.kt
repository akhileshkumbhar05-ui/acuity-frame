package com.acuityframe.app.attention

/**
 * A tracked region in a wide preview. The upstream tracker owns the ID and changes
 * the revision when earlier detail evidence no longer describes the region.
 */
data class RegionObservation(
    val trackId: String,
    val revision: Long,
    val relevance: Float,
    val previewConfidence: Float,
) {
    init {
        require(trackId.isNotBlank())
        require(relevance in 0f..1f)
        require(previewConfidence in 0f..1f)
    }
}

data class AttentionCandidate(
    val trackId: String,
    val relevance: Float,
    val confidence: Float,
)

internal fun AttentionCandidate.priority(): Float = relevance * (1f - confidence)

fun interface AttentionPolicy {
    /** Return a candidate's track ID, or null to hold. */
    fun select(candidates: List<AttentionCandidate>): String?
}

/** The caller resolves this track ID to its latest location before inspecting it. */
class InspectionRequest internal constructor(val trackId: String, val revision: Long)

/**
 * Maintains evidence for the current set of visible tracks and requests one inspection
 * at a time. Call all methods from the same serial frame-processing context.
 */
class AttentionLoop(
    private val policy: AttentionPolicy = AttentionPolicy { candidates ->
        candidates.maxByOrNull(AttentionCandidate::priority)?.trackId
    },
) {
    private data class RegionMemory(
        val revision: Long,
        val previewConfidence: Float,
        var inspectionConfidence: Float? = null,
    )

    private var memory = emptyMap<String, RegionMemory>()
    private var pending: InspectionRequest? = null

    /**
     * Supply the complete set of visible tracks for the latest frame. A disappeared
     * track loses its evidence, even if the tracker later reuses its ID and revision.
     */
    fun observe(regions: List<RegionObservation>): InspectionRequest? {
        val visible = regions.associateBy { it.trackId }
        require(visible.size == regions.size) { "Track IDs must be unique in a frame." }

        memory = visible.mapValues { (id, region) ->
            val prior = memory[id]?.takeIf { it.revision == region.revision }
            RegionMemory(region.revision, region.previewConfidence, prior?.inspectionConfidence)
        }
        val current = pending
        if (current != null && memory[current.trackId]?.revision == current.revision) return null
        pending = null

        val candidates = regions.mapNotNull { region ->
            val stored = memory.getValue(region.trackId)
            if (stored.inspectionConfidence != null ||
                region.previewConfidence == 1f || region.relevance == 0f
            ) {
                null
            } else {
                AttentionCandidate(region.trackId, region.relevance, region.previewConfidence)
            }
        }

        val selectedId = policy.select(candidates) ?: return null
        require(candidates.any { it.trackId == selectedId }) { "Policy selected an ineligible track." }
        val selected = visible.getValue(selectedId)
        return InspectionRequest(selected.trackId, selected.revision).also { pending = it }
    }

    /**
     * Accepts a result only for the active request. Pass null if the inspection
     * failed or was canceled, allowing the next frame to request another look.
     */
    fun complete(request: InspectionRequest, confidence: Float?): Boolean {
        if (request !== pending) return false
        require(confidence == null || confidence in 0f..1f)
        memory.getValue(request.trackId).inspectionConfidence = confidence
        pending = null
        return true
    }

    /** Returns confidence for the latest set of visible tracks. */
    fun confidenceFor(trackId: String): Float? {
        val region = memory[trackId] ?: return null
        return maxOf(region.previewConfidence, region.inspectionConfidence ?: 0f)
    }
}
