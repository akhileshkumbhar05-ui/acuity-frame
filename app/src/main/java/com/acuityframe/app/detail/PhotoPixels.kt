package com.acuityframe.app.detail

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import androidx.exifinterface.media.ExifInterface
import java.io.InputStream

/** Decodes the scene for display and the selected region directly from the original JPEG. */
internal class PhotoPixels(private val open: () -> InputStream) {
    private val orientation = open().use { stream ->
        val value = ExifInterface(stream).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
        PhotoOrientation.entries.firstOrNull { it.exif == value } ?: PhotoOrientation.NORMAL
    }

    fun overview(maxEdge: Int): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, bounds) }
        require(bounds.outWidth > 0 && bounds.outHeight > 0)
        val options = BitmapFactory.Options().apply { inSampleSize = 1 }
        while (maxOf(bounds.outWidth, bounds.outHeight) / options.inSampleSize > maxEdge) {
            options.inSampleSize *= 2
        }
        return upright(requireNotNull(open().use { BitmapFactory.decodeStream(it, null, options) }))
    }

    @Suppress("DEPRECATION") // The stream overload is available on Android 8.
    fun detail(point: PhotoPoint): Bitmap = open().use { stream ->
        val decoder = requireNotNull(BitmapRegionDecoder.newInstance(stream, false))
        try {
            val bounds = detailCrop(decoder.width, decoder.height, orientation, point)
            val rect = Rect(bounds.left, bounds.top, bounds.right, bounds.bottom)
            upright(requireNotNull(decoder.decodeRegion(rect, BitmapFactory.Options())))
        } finally {
            decoder.recycle()
        }
    }

    private fun upright(bitmap: Bitmap): Bitmap {
        if (orientation == PhotoOrientation.NORMAL) return bitmap
        val matrix = Matrix().apply {
            setRotate(orientation.rotation)
            if (orientation.mirrored) postScale(-1f, 1f)
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, false).also {
            if (it !== bitmap) bitmap.recycle()
        }
    }
}
