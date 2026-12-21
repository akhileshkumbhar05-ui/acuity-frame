package com.acuityframe.app.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

internal class AttentionOverlay(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var faces = emptyList<RectF>()
    private var selected: RectF? = null

    fun update(faces: List<RectF>, selected: RectF?) {
        this.faces = faces
        this.selected = selected
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        paint.color = Color.argb(170, 255, 255, 255)
        paint.strokeWidth = density
        for (face in faces) canvas.drawRoundRect(face, 8 * density, 8 * density, paint)
        selected?.let {
            paint.color = Color.rgb(195, 255, 87)
            paint.strokeWidth = 3 * density
            canvas.drawRoundRect(it, 8 * density, 8 * density, paint)
        }
    }
}
