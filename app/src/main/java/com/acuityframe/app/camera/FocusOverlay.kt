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
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.acuityframe.app.R

/** Shows feedback only for a user-initiated focus request. */
internal class FocusOverlay(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }
    private var preview: PreviewView? = null
    private var camera: Camera? = null
    private var tap: PointF? = null
    private var marker: PointF? = null
    private var requestId = 0L
    private val hideMarker = Runnable {
        marker = null
        invalidate()
    }
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent): Boolean = true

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
        tap = null
        removeCallbacks(hideMarker)
        hideMarker.run()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        val handled = gestures.onTouchEvent(event)
        return if (tap != null) performClick() else handled
    }

    override fun performClick(): Boolean {
        super.performClick()
        val point = tap ?: PointF(width / 2f, height / 2f)
        tap = null
        val preview = preview ?: return false
        val camera = camera ?: return false
        if (!isEnabled) return false

        val meteringPoint = preview.meteringPointFactory.createPoint(point.x, point.y)
        val action = FocusMeteringAction.Builder(
            meteringPoint,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE,
        ).build()
        if (!camera.cameraInfo.isFocusMeteringSupported(action)) {
            Toast.makeText(context, R.string.camera_focus_unavailable, Toast.LENGTH_SHORT).show()
            return true
        }

        val id = ++requestId
        marker = point
        paint.color = Color.WHITE
        invalidate()
        removeCallbacks(hideMarker)
        postDelayed(hideMarker, 2000L)

        val future = camera.cameraControl.startFocusAndMetering(action)
        future.addListener({
            if (id != requestId || marker == null || !isAttachedToWindow) return@addListener
            val focused = try {
                future.get().isFocusSuccessful
            } catch (error: Exception) {
                Log.d("AcuityCamera", "Focus request did not complete", error)
                false
            }
            paint.color = if (focused) Color.rgb(174, 235, 105) else Color.rgb(255, 198, 89)
            invalidate()
            removeCallbacks(hideMarker)
            postDelayed(hideMarker, 850L)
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
