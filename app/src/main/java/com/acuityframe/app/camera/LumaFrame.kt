package com.acuityframe.app.camera

import android.graphics.Rect
import androidx.camera.core.ImageProxy
import kotlin.math.abs

/** Reads the Y plane in upright crop coordinates while its ImageProxy is open. */
internal class LumaFrame(image: ImageProxy) {
    private val crop = Rect(image.cropRect)
    private val rotation = image.imageInfo.rotationDegrees
    private val plane = image.planes[0]
    private val buffer = plane.buffer.duplicate()
    private val offset = buffer.position()
    val width = if (rotation % 180 == 0) crop.width() else crop.height()
    val height = if (rotation % 180 == 0) crop.height() else crop.width()

    fun sample(x: Int, y: Int): Int {
        val index = when (rotation) {
            90 -> (crop.top + crop.height() - 1 - x) * plane.rowStride + (crop.left + y) * plane.pixelStride
            180 -> (crop.top + crop.height() - 1 - y) * plane.rowStride +
                (crop.left + crop.width() - 1 - x) * plane.pixelStride
            270 -> (crop.top + x) * plane.rowStride +
                (crop.left + crop.width() - 1 - y) * plane.pixelStride
            else -> (crop.top + y) * plane.rowStride + (crop.left + x) * plane.pixelStride
        }
        return buffer.get(offset + index).toInt() and 0xff
    }

    /** Local luma contrast is a rough detail signal, influenced by noise and texture. */
    fun inspect(bounds: RegionBounds): Float? {
        val (left, top, right, bottom) = bounds
        val step = maxOf(1, maxOf(right - left, bottom - top) / 48)
        var contrast = 0L
        var samples = 0
        for (y in top until bottom - 1 step step) {
            for (x in left until right - 1 step step) {
                val center = sample(x, y)
                contrast += abs(center - sample(x + 1, y)) + abs(center - sample(x, y + 1))
                samples += 2
            }
        }
        return if (samples == 0) null else (contrast.toFloat() / samples / 24f).coerceIn(0f, 1f)
    }
}
