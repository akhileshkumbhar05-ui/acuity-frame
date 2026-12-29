package com.acuityframe.app.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.util.AttributeSet
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import androidx.camera.core.Camera
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.FocusMeteringResult
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.acuityframe.app.R
import com.acuityframe.app.detail.PhotoPoint
import com.google.common.util.concurrent.ListenableFuture

/** Shows feedback only for a user-initiated focus request. */
internal class FocusOverlay(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }
    private var preview: PreviewView? = null
    private var camera: Camera? = null
    var onInspect: ((PhotoPoint) -> Unit)? = null
    var focusSize: ((PhotoPoint) -> Float)? = null

    /** Where a point on the screen is in the camera's picture, both as shares of their size. */
    var inPicture: (PhotoPoint) -> PhotoPoint = { it }
    private var pendingFocus: ListenableFuture<FocusMeteringResult>? = null
    var capturePending = false

    /** The spot the camera was last asked to focus on, or null while it chooses for itself. */
    var focusPoint: PhotoPoint? = null
        private set
    private var tap: PointF? = null
    private var marker: PointF? = null
    private var requestId = 0L
    private val hideMarker = Runnable {
        marker = null
        invalidate()
    }
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent): Boolean = true

        override fun onLongPress(event: MotionEvent) {
            tap = PointF(event.x, event.y)
            performLongClick()
        }

        override fun onSingleTapUp(event: MotionEvent): Boolean {
            tap = PointF(event.x, event.y)
            return true
        }
    })

    fun bind(preview: PreviewView, camera: Camera) {
        this.preview = preview
        this.camera = camera
        clear()
    }

    fun setStreaming(streaming: Boolean) {
        isEnabled = streaming
        if (!streaming) clear()
    }

    fun clear() {
        requestId++
        focusPoint = null
        pendingFocus = null
        tap = null
        removeCallbacks(hideMarker)
        hideMarker.run()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        if (capturePending) return true
        val handled = gestures.onTouchEvent(event)
        return if (tap != null) performClick() else handled
    }

    override fun performClick(): Boolean {
        super.performClick()
        return focusAt(tapPoint())
    }

    override fun performLongClick(): Boolean {
        val inspect = onInspect ?: return super.performLongClick()
        if (width <= 0 || height <= 0) return false
        val point = tapPoint()
        val normalized = PhotoPoint((point.x / width).coerceIn(0f, 1f), (point.y / height).coerceIn(0f, 1f))
        return focusAt(point) { inspect(normalized) }
    }

    private fun tapPoint(): PointF = (tap ?: PointF(width / 2f, height / 2f)).also { tap = null }

    fun afterFocus(action: () -> Unit) {
        val focus = pendingFocus
        if (focus == null || focus.isDone) action()
        else focus.addListener(action, ContextCompat.getMainExecutor(context))
    }

    private fun focusAt(point: PointF, onComplete: (() -> Unit)? = null): Boolean {
        val preview = preview ?: return false
        val camera = camera ?: return false
        if (!isEnabled || capturePending || width <= 0 || height <= 0) return false

        val normalized = PhotoPoint((point.x / width).coerceIn(0f, 1f), (point.y / height).coerceIn(0f, 1f))
        val target = inPicture(normalized)
        val size = focusSize?.invoke(target) ?: DepthFocusMap.DEFAULT_SIZE
        val focusArea = preview.meteringPointFactory.createPoint(target.x * width, target.y * height, size)
        val exposurePoint = preview.meteringPointFactory.createPoint(target.x * width, target.y * height)
        val action = FocusMeteringAction.Builder(focusArea, FocusMeteringAction.FLAG_AF)
            .addPoint(exposurePoint, FocusMeteringAction.FLAG_AE)
            .disableAutoCancel()
            .build()
        if (!camera.cameraInfo.isFocusMeteringSupported(action)) {
            if (onComplete == null) {
                Toast.makeText(context, R.string.camera_focus_unavailable, Toast.LENGTH_SHORT).show()
            } else {
                onComplete()
            }
            return true
        }

        val id = ++requestId
        focusPoint = normalized
        marker = point
        paint.color = Color.WHITE
        invalidate()
        removeCallbacks(hideMarker)
        postDelayed(hideMarker, 2000L)

        val future = camera.cameraControl.startFocusAndMetering(action)
        pendingFocus = future
        future.addListener({
            if (id != requestId || !isAttachedToWindow) return@addListener
            pendingFocus = null
            val focused = try {
                future.get().isFocusSuccessful
            } catch (error: Exception) {
                Log.d("AcuityCamera", "Focus request did not complete", error)
                false
            }
            if (marker != null) {
                paint.color = if (focused) Color.rgb(174, 235, 105) else Color.rgb(255, 198, 89)
                invalidate()
                removeCallbacks(hideMarker)
                postDelayed(hideMarker, 850L)
            }
            onComplete?.invoke()
        }, ContextCompat.getMainExecutor(context))
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        marker?.let { canvas.drawCircle(it.x, it.y, 24f * density, paint) }
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }
}
