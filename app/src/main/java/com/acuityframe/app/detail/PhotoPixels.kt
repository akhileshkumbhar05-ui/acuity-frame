package com.acuityframe.app.detail

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import androidx.exifinterface.media.ExifInterface
import java.io.InputStream

internal data class PhotoOverview(val original: Bitmap, val clear: Bitmap)

/** Decodes the scene for display and the selected region directly from the original JPEG. */
internal class PhotoPixels(private val open: () -> InputStream) {
    private val tags = open().use(::ExifInterface)
    private val orientation = tags.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        .let { value -> PhotoOrientation.entries.firstOrNull { it.exif == value } ?: PhotoOrientation.NORMAL }

    /** The part that the app merged with more detail, which fills the screen at life size. */
    val closePart = PhotoPart.read(tags.getAttribute(ExifInterface.TAG_USER_COMMENT))?.moved(orientation.inverse::rawPoint)

    /** Fits all of the photo or a [part] of it within [view]. */
    fun overview(view: PixelSize, part: PhotoPart? = null): PhotoOverview {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, bounds) }
        require(bounds.outWidth > 0 && bounds.outHeight > 0)
        val crop = part?.moved(orientation::rawPoint)?.let {
            val left = (it.left * bounds.outWidth).toInt().coerceIn(0, bounds.outWidth - 1)
            val top = (it.top * bounds.outHeight).toInt().coerceIn(0, bounds.outHeight - 1)
            Rect(
                left, top, (it.right * bounds.outWidth).toInt().coerceIn(left + 1, bounds.outWidth),
                (it.bottom * bounds.outHeight).toInt().coerceIn(top + 1, bounds.outHeight),
            )
        }
        val sourceSize = PixelSize(crop?.width() ?: bounds.outWidth, crop?.height() ?: bounds.outHeight)
        val rawView = if (orientation.swapsAxes) PixelSize(view.height, view.width) else view
        val fittedSize = sourceSize.fitWithin(rawView)

        val options = BitmapFactory.Options().apply { inSampleSize = 1 }
        while (sourceSize.width / options.inSampleSize / 2 >= fittedSize.width &&
            sourceSize.height / options.inSampleSize / 2 >= fittedSize.height
        ) {
            options.inSampleSize *= 2
        }
        val decoded = requireNotNull(open().use { if (crop == null) BitmapFactory.decodeStream(it, null, options) else region(it, crop, options) })
        val decodedSize = PixelSize(decoded.width, decoded.height)
        val renderSize = decodedSize.fitWithin(fittedSize)
        val pixels = try {
            areaResample(decodedSize, renderSize) { y, row ->
                decoded.getPixels(row, 0, decoded.width, 0, y, decoded.width, 1)
            }
        } finally {
            decoded.recycle()
        }

        fun render(): Bitmap = upright(
            Bitmap.createBitmap(pixels, renderSize.width, renderSize.height, Bitmap.Config.ARGB_8888),
        ).apply { density = Bitmap.DENSITY_NONE }

        val original = render()
        clarifyEdges(pixels, renderSize)
        return PhotoOverview(original, render())
    }

    fun detail(point: PhotoPoint): Bitmap {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, size) }
        val bounds = detailCrop(size.outWidth, size.outHeight, orientation, point)
        val rect = Rect(bounds.left, bounds.top, bounds.right, bounds.bottom)
        return upright(requireNotNull(open().use { region(it, rect, BitmapFactory.Options()) }))
    }

    @Suppress("DEPRECATION") // The stream overload is available on Android 8.
    private fun region(stream: InputStream, part: Rect, options: BitmapFactory.Options): Bitmap? {
        val decoder = requireNotNull(BitmapRegionDecoder.newInstance(stream, false))
        try {
            return decoder.decodeRegion(part, options)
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
