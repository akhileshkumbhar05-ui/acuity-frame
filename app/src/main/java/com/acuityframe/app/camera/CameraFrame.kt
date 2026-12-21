package com.acuityframe.app.camera

import android.graphics.Rect
import androidx.camera.core.ImageProxy

/** Reads a YUV 4:2:0 frame in upright crop coordinates while the ImageProxy is open. */
internal class CameraFrame(image: ImageProxy) {
    private class Plane(plane: ImageProxy.PlaneProxy) {
        private val buffer = plane.buffer.duplicate()
        private val offset = buffer.position()
        private val rowStride = plane.rowStride
        private val pixelStride = plane.pixelStride

        fun sample(x: Int, y: Int): Int = buffer.get(offset + y * rowStride + x * pixelStride).toInt() and 0xff
    }

    private val crop = Rect(image.cropRect)
    private val rotation = image.imageInfo.rotationDegrees
    private val yPlane = Plane(image.planes[0])
    private val uPlane = Plane(image.planes[1])
    private val vPlane = Plane(image.planes[2])
    val width = if (rotation % 180 == 0) crop.width() else crop.height()
    val height = if (rotation % 180 == 0) crop.height() else crop.width()

    fun sample(x: Int, y: Int): Int {
        val sourceX = crop.left + when (rotation) {
            90 -> y
            180 -> crop.width() - 1 - x
            270 -> crop.width() - 1 - y
            else -> x
        }
        val sourceY = crop.top + when (rotation) {
            90 -> crop.height() - 1 - x
            180 -> crop.height() - 1 - y
            270 -> x
            else -> y
        }
        return SceneColor.pack(
            yPlane.sample(sourceX, sourceY),
            uPlane.sample(sourceX / 2, sourceY / 2),
            vPlane.sample(sourceX / 2, sourceY / 2),
        )
    }

    /** Local luminance and chroma contrast are rough indicators of visible detail. */
    fun inspect(bounds: RegionBounds): Float? {
        val (left, top, right, bottom) = bounds
        val step = maxOf(1, maxOf(right - left, bottom - top) / 48)
        var contrast = 0L
        var samples = 0
        for (y in top until bottom - 1 step step) {
            for (x in left until right - 1 step step) {
                val center = sample(x, y)
                contrast += SceneColor.difference(center, sample(x + 1, y)) +
                    SceneColor.difference(center, sample(x, y + 1))
                samples += 2
            }
        }
        return if (samples == 0) null else (contrast.toFloat() / samples / 24f).coerceIn(0f, 1f)
    }
}
