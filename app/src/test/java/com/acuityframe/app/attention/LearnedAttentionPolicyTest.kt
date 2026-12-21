package com.acuityframe.app.attention

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LearnedAttentionPolicyTest {
    private val detail = AttentionCandidate("detail", relevance = 0.3f, confidence = 0.2f)
    private val change = AttentionCandidate("change", relevance = 0.5f, confidence = 0.05f)
    private val candidates = listOf(detail, change)

    @Test
    fun learnedStateCanSelectTextureOrWait() {
        val texture = LearnedAttentionPolicy(mapOf("101" to LearnedAttentionPolicy.Action.TEXTURE))
        val wait = LearnedAttentionPolicy(mapOf("101" to LearnedAttentionPolicy.Action.WAIT))
        assertEquals("detail", texture.select(candidates))
        assertNull(wait.select(candidates))
    }

    @Test
    fun unseenStateUsesBaselinePriority() {
        val policy = LearnedAttentionPolicy(mapOf("000" to LearnedAttentionPolicy.Action.WAIT))
        assertEquals("change", policy.select(candidates))
        assertNull(policy.select(emptyList()))
    }
}
