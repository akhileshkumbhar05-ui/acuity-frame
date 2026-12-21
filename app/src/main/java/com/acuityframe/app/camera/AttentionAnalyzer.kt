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
import com.acuityframe.app.attention.AttentionPolicy
import com.acuityframe.app.attention.InspectionRequest

@OptIn(TransformExperimental::class)
internal class AttentionAnalyzer(
    private val policySource: () -> AttentionPolicy?,
    private val publish: (Frame) -> Unit,
) : ImageAnalysis.Analyzer {
    data class Frame(
        val transform: OutputTransform,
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
    private var tracker = SceneTracker()
    private var attention = AttentionLoop()
    private var activePolicy: AttentionPolicy? = null
    private var lastAnalysis = -1L
    private var completion: Inspection? = null
    private var highlight: InspectionRequest? = null
    private var highlightTime = 0L

    override fun analyze(image: ImageProxy) {
        try {
            val now = SystemClock.elapsedRealtime()
            if (lastAnalysis >= 0 && now - lastAnalysis < 125) return
            val policy = policySource()
            val policyChanged = policy !== activePolicy
            val analysisGap = lastAnalysis >= 0 && now - lastAnalysis > 1000
            if (policyChanged || analysisGap) {
                completion?.let { Log.d(TAG, "discarded region=${it.request.trackId} after attention reset") }
                tracker = SceneTracker()
                attention = if (policy == null) AttentionLoop() else AttentionLoop(policy)
                activePolicy = policy
                completion = null
                highlight = null
                Log.d(TAG, if (policy == null) "policy=baseline" else "policy=learned")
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
        val regions = tracker.update(luma.width, luma.height, luma::sample)
        val request = attention.observe(regions.map { it.observation })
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
                "$result region=${previous.request.trackId} revision=${previous.request.revision} " +
                    "inspectionUs=${previous.inspectionNanos / 1000} " +
                    "decisionToFeedbackMs=${SystemClock.elapsedRealtime() - previous.requestedAt}",
            )
        }

        if (request != null) {
            val region = regions.first { it.observation.trackId == request.trackId }
            val requestedAt = SystemClock.elapsedRealtime()
            val started = SystemClock.elapsedRealtimeNanos()
            try {
                val detail = luma.inspect(region.bounds)
                completion = Inspection(request, detail, SystemClock.elapsedRealtimeNanos() - started, requestedAt)
            } catch (error: RuntimeException) {
                attention.complete(request, null)
                throw error
            }
            highlight = request
            highlightTime = requestedAt
            Log.d(TAG, "selected region=${request.trackId} revision=${request.revision}")
        }

        val selected = highlight?.takeIf { SystemClock.elapsedRealtime() - highlightTime < 650 }?.let { current ->
            regions.firstOrNull {
                it.observation.trackId == current.trackId && it.observation.revision == current.revision
            }?.bounds?.let { (left, top, right, bottom) ->
                RectF(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
            }
        }
        publish(Frame(transformFactory.getOutputTransform(image), selected))
    }

    private companion object {
        const val TAG = "AcuityAttention"
    }
}
