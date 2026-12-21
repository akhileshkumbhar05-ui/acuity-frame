package com.acuityframe.app.camera

import kotlin.math.abs

/** Relative inverse depth from a single viewport frame. */
internal class DepthFocusMap private constructor(
    private val depth: FloatArray,
    private val width: Int,
    private val height: Int,
    private val separation: Float,
) {
    fun meteringSize(x: Float, y: Float): Float {
        val center = at(x, y)
        if (!center.isFinite()) return DEFAULT_SIZE
        // Look for a depth boundary within the normal metering area around the tap.
        for (dy in -1..1) {
            for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                val neighbor = at(x + dx * PROBE_OFFSET, y + dy * PROBE_OFFSET)
                if (abs(neighbor - center) >= separation) return NARROW_SIZE
            }
        }
        return DEFAULT_SIZE
    }

    private fun at(x: Float, y: Float): Float {
        val column = (x * width).toInt().coerceIn(0, width - 1)
        val row = (y * height).toInt().coerceIn(0, height - 1)
        return depth[row * width + column]
    }

    companion object {
        const val DEFAULT_SIZE = 0.15f
        private const val NARROW_SIZE = 0.06f
        private const val PROBE_OFFSET = 0.07f

        fun from(depth: FloatArray, width: Int, height: Int): DepthFocusMap? {
            if (width < 2 || height < 2 || depth.size != width * height) return null
            // Use a coarse sample and trim the tails so a few extreme pixels do not set the scale.
            val samples = FloatArray(((width + 3) / 4) * ((height + 3) / 4))
            var count = 0
            for (row in 0 until height step 4) {
                for (column in 0 until width step 4) {
                    val value = depth[row * width + column]
                    if (value.isFinite()) samples[count++] = value
                }
            }
            if (count < 4) return null
            samples.sort(0, count)
            val low = samples[count / 20]
            val high = samples[count - 1 - count / 20]
            val spread = high - low
            if (!spread.isFinite() || spread <= maxOf(abs(low), abs(high), 1f) * 0.01f) return null
            return DepthFocusMap(depth, width, height, spread * 0.24f)
        }
    }
}
