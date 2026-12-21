package com.acuityframe.app.camera

import android.graphics.Bitmap
import android.graphics.Rect
import android.media.FaceDetector
import androidx.camera.core.ImageProxy
import kotlin.math.abs
import kotlin.math.roundToInt

/** Reads the Y plane in upright crop coordinates while its ImageProxy is open. */
internal class LumaFrame(image: ImageProxy) {
    private val crop = Rect(image.cropRect)
    private val rotation = image.imageInfo.rotationDegrees
    private val plane = image.planes[0]
    private val buffer = plane.buffer.duplicate()
    private val offset = buffer.position()
    val width = if (rotation % 180 == 0) crop.width() else crop.height()
    val height = if (rotation % 180 == 0) crop.height() else crop.width()

    private fun sample(x: Int, y: Int): Int {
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

    fun detectFaces(): List<FaceBounds> {
        val detectionWidth = minOf(width, 320).let { it - it % 2 }
        val detectionHeight = (height.toDouble() * detectionWidth / width).roundToInt()
        if (detectionWidth < 2 || detectionHeight < 2) return emptyList()

        val pixels = IntArray(detectionWidth * detectionHeight)
        for (y in 0 until detectionHeight) {
            val sourceY = y * height / detectionHeight
            for (x in 0 until detectionWidth) {
                val gray = sample(x * width / detectionWidth, sourceY)
                pixels[y * detectionWidth + x] = (0xff shl 24) or (gray * 0x010101)
            }
        }
        val bitmap = Bitmap.createBitmap(detectionWidth, detectionHeight, Bitmap.Config.RGB_565)
        return try {
            bitmap.setPixels(pixels, 0, detectionWidth, 0, 0, detectionWidth, detectionHeight)
            val found = arrayOfNulls<FaceDetector.Face>(5)
            val count = FaceDetector(detectionWidth, detectionHeight, found.size).findFaces(bitmap, found)
            val center = android.graphics.PointF()
            found.take(count).mapNotNull { face ->
                face ?: return@mapNotNull null
                if (face.confidence() < FaceDetector.Face.CONFIDENCE_THRESHOLD) return@mapNotNull null
                face.getMidPoint(center)
                val eyeDistance = face.eyesDistance()
                val left = ((center.x - eyeDistance) / detectionWidth).coerceIn(0f, 1f)
                val top = ((center.y - eyeDistance) / detectionHeight).coerceIn(0f, 1f)
                val right = ((center.x + eyeDistance) / detectionWidth).coerceIn(0f, 1f)
                val bottom = ((center.y + eyeDistance * 1.5f) / detectionHeight).coerceIn(0f, 1f)
                if (right > left && bottom > top) FaceBounds(left, top, right, bottom) else null
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** Local luma contrast is a rough detail signal, influenced by noise and texture. */
    fun inspect(bounds: FaceBounds): Float? {
        val left = (bounds.left * width).toInt()
        val top = (bounds.top * height).toInt()
        val right = (bounds.right * width).toInt()
        val bottom = (bounds.bottom * height).toInt()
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
