package com.acuityframe.app.burst

import android.graphics.Bitmap
import android.hardware.camera2.params.LensShadingMap
import com.acuityframe.app.detail.PixelSize
import com.acuityframe.app.detail.clarifyEdges
import java.util.stream.IntStream
import kotlin.math.pow

/** The camera's own color decisions for the reference frame. [toSrgb] is row-major. */
internal class ColorRendering(val gains: FloatArray, val toSrgb: FloatArray, val shading: LensShadingMap?)

/** Turns merged sensor data into an sRGB picture, using the same edge clarity as photo review. */
internal fun renderBurst(merger: BurstMerger, format: RawFormat, color: ColorRendering): Bitmap {
    val bitmap = Bitmap.createBitmap(format.width, format.height, Bitmap.Config.ARGB_8888)
    // shortcut: one exposure lift for the whole photo, use local tone mapping once highlights matter.
    val sorted = merger.reference.data.filterIndexed { i, _ -> i % 101 == 0 }.sorted()
    val exposure = (0.8f / sorted[sorted.size * 99 / 100].coerceAtLeast(0.01f) / color.gains[1]).coerceIn(1f, 4f)

    IntStream.range(0, (format.height + STRIP - 1) / STRIP).parallel().forEach { strip ->
        val first = strip * STRIP
        val last = minOf(first + STRIP, format.height)
        // Edge clarity needs one neighboring row on each side.
        val top = maxOf(0, first - 1)
        val bottom = minOf(format.height, last + 1)
        val rgb = FloatArray((bottom - top) * format.width * 3)
        merger.mergeRows(top, bottom, rgb)
        val pixels = IntArray((bottom - top) * format.width) { i ->
            develop(rgb, i * 3, i % format.width, top + i / format.width, format, color, exposure)
        }
        clarifyEdges(pixels, PixelSize(format.width, bottom - top))
        synchronized(bitmap) {
            bitmap.setPixels(pixels, (first - top) * format.width, format.width, 0, first, format.width, last - first)
        }
    }
    return bitmap
}

private fun develop(
    rgb: FloatArray, offset: Int, x: Int, y: Int, format: RawFormat, color: ColorRendering, exposure: Float,
): Int {
    // Clipped sensor pixels must reach 1 in every channel, or highlights turn pink.
    val r = (rgb[offset] * color.gains[0] * shade(color.shading, 0, x, y, format)).coerceIn(0f, 1f)
    val g = (rgb[offset + 1] * color.gains[1] * shade(color.shading, 1, x, y, format)).coerceIn(0f, 1f)
    val b = (rgb[offset + 2] * color.gains[2] * shade(color.shading, 3, x, y, format)).coerceIn(0f, 1f)
    val m = color.toSrgb
    return (255 shl 24) or
        (encode((m[0] * r + m[1] * g + m[2] * b) * exposure) shl 16) or
        (encode((m[3] * r + m[4] * g + m[5] * b) * exposure) shl 8) or
        encode((m[6] * r + m[7] * g + m[8] * b) * exposure)
}

private fun shade(map: LensShadingMap?, channel: Int, x: Int, y: Int, format: RawFormat): Float {
    if (map == null) return 1f
    val column = x.toFloat() / (format.width - 1) * (map.columnCount - 1)
    val row = y.toFloat() / (format.height - 1) * (map.rowCount - 1)
    val left = column.toInt()
    val top = row.toInt()
    val right = minOf(left + 1, map.columnCount - 1)
    val bottom = minOf(top + 1, map.rowCount - 1)
    val fx = column - left
    val fy = row - top
    return (map.getGainFactor(channel, left, top) * (1 - fx) + map.getGainFactor(channel, right, top) * fx) * (1 - fy) +
        (map.getGainFactor(channel, left, bottom) * (1 - fx) + map.getGainFactor(channel, right, bottom) * fx) * fy
}

private fun encode(linear: Float): Int = SRGB[(linear.coerceIn(0f, 1f) * (SRGB.size - 1) + 0.5f).toInt()].toInt() and 255

private const val STRIP = 64
private val SRGB = ByteArray(1 shl 14) {
    val linear = it / ((1 shl 14) - 1f)
    val encoded = if (linear <= 0.0031308f) 12.92f * linear else 1.055f * linear.pow(1 / 2.4f) - 0.055f
    (encoded * 255 + 0.5f).toInt().toByte()
}
