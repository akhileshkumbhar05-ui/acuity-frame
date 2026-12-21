package com.acuityframe.app.attention

/** A small, versioned action table exported by the Python replay trainer. */
internal class LearnedAttentionPolicy(private val actions: Map<String, Action>) : AttentionPolicy {
    enum class Action {
        PRIORITY,
        TEXTURE,
        WAIT,
    }

    override fun select(candidates: List<AttentionCandidate>): String? {
        val priority = candidates.maxByOrNull(AttentionCandidate::priority) ?: return null
        val texture = candidates.maxByOrNull { it.confidence } ?: return null
        val state = buildString {
            append(if (priority.relevance >= 0.35f) '1' else '0')
            append(if (priority.confidence >= 0.15f) '1' else '0')
            append(if (texture.confidence >= 0.15f) '1' else '0')
        }
        return when (actions[state] ?: Action.PRIORITY) {
            Action.PRIORITY -> priority.trackId
            Action.TEXTURE -> texture.trackId
            Action.WAIT -> null
        }
    }
}
