package com.acuityframe.app.camera

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A tiny network that sharpens every frame on the graphics chip. It learned from a far larger one, see the README.
 * Each layer looks at 3 x 3 pixels, and keeps [FEATURES] values between 0 and 1 for each pixel, four in a texture.
 */
internal object LiveDetail {
    const val FEATURES = 4
    const val LAYERS = 3
    private const val COLORS = 3
    private const val WEIGHTS = FEATURES * (COLORS * 9 + 1) + (LAYERS - 1) * FEATURES * (FEATURES * 9 + 1) + FEATURES * 9 + 1

    fun read(bytes: ByteArray): FloatArray {
        val floats = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(floats.remaining()).also(floats::get).also { check(it.size == WEIGHTS) { "Wrong live detail weights" } }
    }

    /**
     * The fragment shaders of each layer, one for every four values it makes. They read textures `t0`, `t1` and so on.
     * The last one adds what the network found to the picture, which it reads from `picture`.
     */
    fun shaders(weights: FloatArray): List<List<String>> {
        var next = 0
        return List(LAYERS + 1) { layer ->
            val inputs = if (layer == 0) COLORS else FEATURES
            val outputs = if (layer == LAYERS) 1 else FEATURES
            // For each output its offset, then the weights by row from the top, column and input.
            val kernels = List(outputs) { weights.copyOfRange(next, next + 1 + 9 * inputs).also { next += it.size } }
            kernels.chunked(4) { shader(it, inputs, last = layer == LAYERS) }
        }
    }

    private fun shader(kernels: List<FloatArray>, inputs: Int, last: Boolean): String {
        val textures = (inputs + 3) / 4
        // Four sums at once. The last layer has only one, and the others stay zero.
        fun four(value: (FloatArray) -> Float) = List(4) { kernels.getOrNull(it)?.let(value) ?: 0f }.joinToString()
        val sums = (0 until 9).flatMap { place ->
            List(textures) { texture ->
                val columns = List(4) { i ->
                    val input = texture * 4 + i
                    four { if (input < inputs) it[1 + place * inputs + input] else 0f }
                }
                // Rows count up from the bottom in OpenGL.
                val spot = "place + pixel * vec2(${place % 3 - 1}.0, ${1 - place / 3}.0)"
                "sum += mat4(${columns.joinToString()}) * texture2D(t$texture, $spot);"
            }
        }
        val result = if (last) "vec4(texture2D(picture, place).rgb + 0.5 * sum.x, 1.0)" else "sum"
        return """
            precision highp float;
            ${List(textures) { "uniform sampler2D t$it;" }.joinToString(" ")}
            uniform sampler2D picture;
            uniform vec2 pixel;
            varying vec2 place;
            void main() {
                vec4 sum = vec4(${four { it[0] }});
                ${sums.joinToString("\n                ")}
                gl_FragColor = $result;
            }
        """
    }
}
