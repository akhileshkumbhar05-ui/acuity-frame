package com.acuityframe.app.camera

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Coordinates are normalized to the upright, visible image crop. */
internal data class FaceBounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
    val area get() = width * height
    val centerX get() = (left + right) / 2
    val centerY get() = (top + bottom) / 2

    fun overlap(other: FaceBounds): Float {
        val w = (min(right, other.right) - max(left, other.left)).coerceAtLeast(0f)
        val h = (min(bottom, other.bottom) - max(top, other.top)).coerceAtLeast(0f)
        return w * h / (area + other.area - w * h)
    }
}

internal data class TrackedFace(val id: String, val revision: Long, val bounds: FaceBounds)

/** Associates nearby detections geometrically. IDs are local to this preview session. */
internal class FaceTracker {
    private data class Track(val face: TrackedFace, val anchor: FaceBounds)
    private data class Match(val detection: Int, val track: Track, val overlap: Float)

    private var tracks = emptyList<Track>()
    private var nextId = 1L

    fun update(detections: List<FaceBounds>): List<TrackedFace> {
        val pairs = detections.flatMapIndexed { index, bounds ->
            tracks.map { track -> Match(index, track, bounds.overlap(track.face.bounds)) }
        }.filter { it.overlap >= 0.25f }.sortedByDescending { it.overlap }

        val assigned = mutableMapOf<Int, Track>()
        val used = mutableSetOf<String>()
        for (pair in pairs) {
            if (pair.detection !in assigned && used.add(pair.track.face.id)) {
                assigned[pair.detection] = pair.track
            }
        }

        tracks = detections.mapIndexed { index, bounds ->
            val prior = assigned[index]
            if (prior == null) {
                Track(TrackedFace((nextId++).toString(), 0, bounds), bounds)
            } else {
                val anchor = prior.anchor
                val changed = abs(bounds.centerX - anchor.centerX) > anchor.width * 0.3f ||
                    abs(bounds.centerY - anchor.centerY) > anchor.height * 0.3f ||
                    bounds.area / anchor.area !in 0.65f..1.55f
                val revision = if (changed) prior.face.revision + 1 else prior.face.revision
                Track(prior.face.copy(revision = revision, bounds = bounds), if (changed) bounds else anchor)
            }
        }
        return tracks.map { it.face }
    }
}
