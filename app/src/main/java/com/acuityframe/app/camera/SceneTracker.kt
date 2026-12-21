package com.acuityframe.app.camera

import com.acuityframe.app.attention.RegionObservation
import kotlin.math.abs

/** Pixel bounds in the upright preview crop. Right and bottom are exclusive. */
internal data class RegionBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

internal data class SceneRegion(val bounds: RegionBounds, val observation: RegionObservation)

/** Tracks evidence by screen region, using no object classes or labels. */
internal class SceneTracker {
    private data class History(val anchor: IntArray, val revision: Long)

    private var frameWidth = 0
    private var frameHeight = 0
    private var history = emptyList<History>()
    private var nextRevision = 0L

    fun update(width: Int, height: Int, sample: (x: Int, y: Int) -> Int): List<SceneRegion> {
        require(width > 0 && height > 0)
        if (width != frameWidth || height != frameHeight) {
            history = emptyList()
            frameWidth = width
            frameHeight = height
        }

        val columns = minOf(width, GRID_SIZE)
        val rows = minOf(height, GRID_SIZE)
        val updated = ArrayList<History>(columns * rows)
        val regions = List(columns * rows) { index ->
            val column = index % columns
            val row = index / columns
            val bounds = RegionBounds(
                column * width / columns,
                row * height / rows,
                (column + 1) * width / columns,
                (row + 1) * height / rows,
            )
            val samples = sampleRegion(bounds, sample)
            val prior = history.getOrNull(index)
            val change = if (prior == null) 0f else meanDifference(prior.anchor, samples)
            val current = if (prior == null || change >= REVISION_THRESHOLD) {
                History(samples, nextRevision++)
            } else {
                prior
            }
            updated.add(current)

            val contrast = (meanContrast(samples) / 48f).coerceAtMost(1f)
            val changePriority = (change / 32f).coerceAtMost(1f)
            SceneRegion(
                bounds,
                RegionObservation(
                    trackId = "region-${row + 1}-${column + 1}",
                    revision = current.revision,
                    relevance = 0.1f + 0.45f * contrast + 0.45f * changePriority,
                    previewConfidence = 0.3f * contrast,
                ),
            )
        }
        history = updated
        return regions
    }

    private fun sampleRegion(bounds: RegionBounds, sample: (Int, Int) -> Int): IntArray {
        val width = bounds.right - bounds.left
        val height = bounds.bottom - bounds.top
        return IntArray(SAMPLES_PER_SIDE * SAMPLES_PER_SIDE) { index ->
            val x = bounds.left + (2 * (index % SAMPLES_PER_SIDE) + 1) * width / (2 * SAMPLES_PER_SIDE)
            val y = bounds.top + (2 * (index / SAMPLES_PER_SIDE) + 1) * height / (2 * SAMPLES_PER_SIDE)
            sample(x, y)
        }
    }

    private fun meanDifference(before: IntArray, after: IntArray): Float =
        before.indices.sumOf { abs(before[it] - after[it]) }.toFloat() / before.size

    private fun meanContrast(samples: IntArray): Float {
        var contrast = 0
        for (y in 0 until SAMPLES_PER_SIDE) {
            for (x in 0 until SAMPLES_PER_SIDE) {
                val index = y * SAMPLES_PER_SIDE + x
                val pixel = samples[index]
                if (x > 0) contrast += abs(pixel - samples[index - 1])
                if (y > 0) contrast += abs(pixel - samples[index - SAMPLES_PER_SIDE])
            }
        }
        return contrast.toFloat() / (2 * SAMPLES_PER_SIDE * (SAMPLES_PER_SIDE - 1))
    }

    private companion object {
        const val GRID_SIZE = 4
        const val SAMPLES_PER_SIDE = 8
        const val REVISION_THRESHOLD = 18f
    }
}
