package com.acuityframe.app.camera

import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.acuityframe.app.attention.AttentionLoop
import com.acuityframe.app.attention.AttentionPolicy
import com.acuityframe.app.attention.InspectionRequest

internal class AttentionAnalyzer(
    private val policySource: () -> AttentionPolicy?,
    private val onFrame: ((CameraFrame) -> Unit)? = null,
) : ImageAnalysis.Analyzer {
    private data class Inspection(
        val request: InspectionRequest,
        val detail: Float?,
        val inspectionNanos: Long,
        val requestedAt: Long,
    )

    private var tracker = SceneTracker()
    private var attention = AttentionLoop()
    private var activePolicy: AttentionPolicy? = null
    private var lastAnalysis = -1L
    private var completion: Inspection? = null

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
        val frame = CameraFrame(image)
        onFrame?.invoke(frame)
        val regions = tracker.update(frame.width, frame.height, frame::sample)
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
                "$result region=${previous.request.trackId} revision=${previous.request.revision} detail=${previous.detail} " +
                    "inspectionUs=${previous.inspectionNanos / 1000} " +
                    "decisionToFeedbackMs=${SystemClock.elapsedRealtime() - previous.requestedAt}",
            )
        }

        if (request != null) {
            val region = regions.first { it.observation.trackId == request.trackId }
            val requestedAt = SystemClock.elapsedRealtime()
            val started = SystemClock.elapsedRealtimeNanos()
            try {
                val detail = frame.inspect(region.bounds)
                completion = Inspection(request, detail, SystemClock.elapsedRealtimeNanos() - started, requestedAt)
            } catch (error: RuntimeException) {
                attention.complete(request, null)
                throw error
            }
            Log.d(
                TAG,
                "selected region=${request.trackId} revision=${request.revision} " +
                    "relevance=${region.observation.relevance} confidence=${region.observation.previewConfidence}",
            )
        }
    }

    private companion object {
        const val TAG = "AcuityAttention"
    }
}
