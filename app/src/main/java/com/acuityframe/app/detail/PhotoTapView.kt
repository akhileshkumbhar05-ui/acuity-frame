package com.acuityframe.app.detail

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView

/** Shows a photo that can be tapped, enlarged with two fingers or a double tap, and moved while enlarged. */
internal class PhotoTapView(context: Context, attrs: AttributeSet) : ImageView(context, attrs) {
    var onPhotoPoint: (PhotoPoint) -> Unit = {}

    /** Told which part is on the screen after it changed, or null when that is all of it. */
    var onPart: (PhotoPart?) -> Unit = {}

    /** What a double tap enlarges to fill the screen. */
    var closePart: PhotoPart? = null
    private var tap: PointF? = null
    private val enlarging = Matrix()
    private var sharp: Bitmap? = null
    private var sharpPart = WHOLE
    private val smooth = Paint(Paint.FILTER_BITMAP_FLAG)
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val factor = detector.scaleFactor.coerceAtMost(LARGEST / enlarged())
            enlarging.postScale(factor, factor, detector.focusX, detector.focusY)
            keepInside()
            return true
        }
    })
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent): Boolean = true

        override fun onScroll(first: MotionEvent?, last: MotionEvent, x: Float, y: Float): Boolean {
            enlarging.postTranslate(-x, -y)
            keepInside()
            return true
        }

        override fun onDoubleTap(event: MotionEvent): Boolean {
            if (enlarged() > 1) showAll() else showClose(PointF(event.x, event.y))
            return true
        }

        override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
            tap = PointF(event.x, event.y)
            return performClick()
        }
    })

    fun enlarged(): Float = FloatArray(9).also(enlarging::getValues)[Matrix.MSCALE_X]

    fun showAll() {
        enlarging.reset()
        keepInside()
        onPart(null)
    }

    /** Fills the screen with [closePart], or enlarges the photo around [point] when there is none. */
    fun showClose(point: PointF = PointF(width / 2f, height / 2f)) {
        val photo = fitted() ?: return
        val part = closePart
        if (part == null) {
            enlarging.setScale(3f, 3f, point.x, point.y)
        } else {
            val to = onView(part, photo)
            val scale = minOf(width / to.width(), height / to.height()).coerceIn(1f, LARGEST)
            enlarging.setTranslate(width / 2f - to.centerX(), height / 2f - to.centerY())
            enlarging.postScale(scale, scale, width / 2f, height / 2f)
        }
        keepInside()
        onPart(visible())
    }

    /** Draws [picture] over the [part] it shows more sharply than the whole photo does. */
    fun setSharp(picture: Bitmap?, part: PhotoPart = WHOLE) {
        sharp = picture
        sharpPart = part
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.concat(enlarging)
        super.onDraw(canvas)
        val picture = sharp
        val photo = fitted()
        if (picture != null && photo != null) canvas.drawBitmap(picture, null, onView(sharpPart, photo), smooth)
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        if (!pinch.isInProgress) gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) onPart(visible())
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        val selected = tap
        tap = null
        if (selected == null) {
            onPhotoPoint(PhotoPoint(0.5f, 0.5f))
            return true
        }
        val bounds = fitted() ?: return false
        enlarging.mapRect(bounds)
        if (bounds.contains(selected.x, selected.y)) {
            onPhotoPoint(PhotoPoint((selected.x - bounds.left) / bounds.width(), (selected.y - bounds.top) / bounds.height()))
        }
        return true
    }

    /** Where the photo is drawn before it is enlarged. */
    private fun fitted(): RectF? = drawable?.let { photo ->
        RectF(0f, 0f, photo.intrinsicWidth.toFloat(), photo.intrinsicHeight.toFloat()).also(imageMatrix::mapRect)
    }

    private fun onView(part: PhotoPart, photo: RectF) = RectF(
        photo.left + part.left * photo.width(), photo.top + part.top * photo.height(),
        photo.left + part.right * photo.width(), photo.top + part.bottom * photo.height(),
    )

    private fun visible(): PhotoPart? {
        if (enlarged() <= 1) return null
        val photo = fitted()?.also(enlarging::mapRect) ?: return null
        return PhotoPart(
            (-photo.left / photo.width()).coerceIn(0f, 1f), (-photo.top / photo.height()).coerceIn(0f, 1f),
            ((width - photo.left) / photo.width()).coerceIn(0f, 1f), ((height - photo.top) / photo.height()).coerceIn(0f, 1f),
        ).takeIf { it.right > it.left && it.bottom > it.top }
    }

    /** Never shows more than an edge of nothing, and centers a side that does not fill the screen. */
    private fun keepInside() {
        if (enlarged() <= 1.01f) enlarging.reset()
        val photo = fitted()?.also(enlarging::mapRect) ?: return
        fun move(from: Float, to: Float, size: Float) =
            if (to - from <= size) (size - to - from) / 2 else if (from > 0) -from else if (to < size) size - to else 0f
        enlarging.postTranslate(move(photo.left, photo.right, width.toFloat()), move(photo.top, photo.bottom, height.toFloat()))
        invalidate()
    }

    private companion object {
        const val LARGEST = 12f
        val WHOLE = PhotoPart(0f, 0f, 1f, 1f)
    }
}
