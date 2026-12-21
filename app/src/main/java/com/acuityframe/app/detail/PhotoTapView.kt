package com.acuityframe.app.detail

import android.content.Context
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.widget.ImageView

internal class PhotoTapView(context: Context, attrs: AttributeSet) : ImageView(context, attrs) {
    var onPhotoPoint: (PhotoPoint) -> Unit = {}
    private var tap: PointF? = null
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent): Boolean = true

        override fun onSingleTapUp(event: MotionEvent): Boolean {
            tap = PointF(event.x, event.y)
            return true
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val handled = gestures.onTouchEvent(event)
        return if (tap != null) performClick() else handled
    }

    override fun performClick(): Boolean {
        super.performClick()
        val selected = tap
        tap = null
        val asset = drawable ?: return false
        if (selected == null) {
            onPhotoPoint(PhotoPoint(0.5f, 0.5f))
            return true
        }

        val bounds = RectF(0f, 0f, asset.intrinsicWidth.toFloat(), asset.intrinsicHeight.toFloat())
        imageMatrix.mapRect(bounds)
        if (bounds.contains(selected.x, selected.y)) {
            onPhotoPoint(PhotoPoint((selected.x - bounds.left) / bounds.width(), (selected.y - bounds.top) / bounds.height()))
        }
        return true
    }
}
