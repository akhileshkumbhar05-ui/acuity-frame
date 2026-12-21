package com.acuityframe.app.camera

import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.view.TransformExperimental
import androidx.camera.view.transform.ImageProxyTransformFactory
import androidx.camera.view.transform.OutputTransform
import com.acuityframe.app.attention.AttentionLoop
import com.acuityframe.app.attention.InspectionRequest
import com.acuityframe.app.attention.RegionObservation
import kotlin.math.sqrt

@OptIn(TransformExperimental::class)
internal class AttentionAnalyzer(
    private val publish: (Frame) -> Unit,
) : ImageAnalysis.Analyzer {
    data class Frame(
        val transform: OutputTransform,
        val faces: List<RectF>,
        val selected: RectF?,
    )

    private data class Inspection(
        val request: InspectionRequest,
        val detail: Float?,
        val inspectionNanos: Long,
        val requestedAt: Long,
    )

    private val transformFactory = ImageProxyTransformFactory().apply {
        isUsingCropRect = true
        isUsingRotationDegrees = true
    }
    private var tracker = FaceTracker()
    private var attention = AttentionLoop()
    private var lastAnalysis = -1L
    private var completion: Inspection? = null
    private var highlight: InspectionRequest? = null
    private var highlightTime = 0L

    override fun analyze(image: ImageProxy) {
        try {
            val now = SystemClock.elapsedRealtime()
            if (lastAnalysis >= 0 && now - lastAnalysis < 125) return
            if (lastAnalysis >= 0 && now - lastAnalysis > 1000) {
                completion?.let { Log.d(TAG, "discarded track=${it.request.trackId} after analysis gap") }
                tracker = FaceTracker()
                attention = AttentionLoop()
                completion = null
                highlight = null
            }
            lastAnalysis = now
            analyzeFrame(image)
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not analyze camera frame", error)
        } finally {
            image.close()
        }
    }

    private fun analyzeFrame(image: ImageProxy) {
        if (image.cropRect.isEmpty) return
        val luma = LumaFrame(image)
        val faces = tracker.update(luma.detectFaces())
        val observations = faces.map { face ->
            val size = sqrt(face.bounds.area)
            RegionObservation(face.id, face.revision, (size * 2).coerceAtMost(1f), size)
        }

        val request = attention.observe(observations)
        // Deliver the same-frame measurement after validating against the next analyzed frame.
        val previous = completion
        completion = null
        if (previous != null) {
            val accepted = attention.complete(previous.request, previous.detail)
            val result = when {
                !accepted -> "discarded"
                previous.detail == null -> "no detail result"
                else -> "accepted"
            }
            Log.d(
                TAG,
                "$result track=${previous.request.trackId} revision=${previous.request.revision} " +
                    "inspectionUs=${previous.inspectionNanos / 1000} " +
                    "decisionToFeedbackMs=${SystemClock.elapsedRealtime() - previous.requestedAt}",
            )
        }

        if (request != null) {
            val face = faces.first { it.id == request.trackId }
            val requestedAt = SystemClock.elapsedRealtime()
            val started = SystemClock.elapsedRealtimeNanos()
            try {
                val detail = luma.inspect(face.bounds)
                completion = Inspection(request, detail, SystemClock.elapsedRealtimeNanos() - started, requestedAt)
            } catch (error: RuntimeException) {
                attention.complete(request, null)
                throw error
            }
            highlight = request
            highlightTime = requestedAt
            Log.d(TAG, "selected track=${request.trackId} revision=${request.revision}")
        }

        val rectangles = faces.map { face ->
            val (left, top, right, bottom) = face.bounds
            RectF(left * luma.width, top * luma.height, right * luma.width, bottom * luma.height)
        }
        val selected = highlight?.takeIf { SystemClock.elapsedRealtime() - highlightTime < 650 }?.let { current ->
            val index = faces.indexOfFirst { it.id == current.trackId && it.revision == current.revision }
            rectangles.getOrNull(index)
        }
        publish(Frame(transformFactory.getOutputTransform(image), rectangles, selected))
    }

    private companion object {
        const val TAG = "AcuityAttention"
    }
}
