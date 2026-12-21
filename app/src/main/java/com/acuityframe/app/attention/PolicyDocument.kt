package com.acuityframe.app.attention

import org.json.JSONObject
import java.io.InputStream

internal object PolicyDocument {
    fun read(stream: InputStream): String {
        val bytes = ByteArray(4097)
        var size = 0
        while (size < bytes.size) {
            val count = stream.read(bytes, size, bytes.size - size)
            if (count == -1) break
            size += count
        }
        require(size in 1..4096) { "Policy document must be at most 4 KiB." }
        return bytes.decodeToString(endIndex = size, throwOnInvalidSequence = true)
    }

    fun parse(text: String): LearnedAttentionPolicy {
        val document = JSONObject(text)
        require(document.getInt("version") == 1) { "Unsupported policy version." }
        val entries = document.getJSONObject("actions")
        val actions = entries.keys().asSequence().associateWith { key ->
            require(key.length == 3 && key.all { it == '0' || it == '1' }) { "Invalid policy state." }
            when (entries.getString(key)) {
                "priority" -> LearnedAttentionPolicy.Action.PRIORITY
                "texture" -> LearnedAttentionPolicy.Action.TEXTURE
                "wait" -> LearnedAttentionPolicy.Action.WAIT
                else -> throw IllegalArgumentException("Invalid policy action.")
            }
        }
        require(actions.isNotEmpty()) { "Policy has no learned states." }
        return LearnedAttentionPolicy(actions)
    }
}
