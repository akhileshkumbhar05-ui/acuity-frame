package com.acuityframe.app.burst

import android.graphics.Bitmap
import android.hardware.camera2.params.LensShadingMap
import java.util.stream.IntStream
import kotlin.math.pow
import kotlin.math.roundToInt

/** The camera's own color decisions for the reference frame. [toSrgb] is row-major. */
internal class ColorRendering(val gains: FloatArray, val toSrgb: FloatArray, val shading: LensShadingMap?)

/** Turns merged sensor data into an sRGB picture, with sharpening that a single frame would be too noisy for. */
internal fun renderBurst(merger: BurstMerger, format: RawFormat, color: ColorRendering): Bitmap {
    val bitmap = Bitmap.createBitmap(format.width, format.height, Bitmap.Config.ARGB_8888)
    // shortcut: one exposure lift for the whole photo, use local tone mapping once highlights matter.
    val sorted = merger.reference.data.filterIndexed { i, _ -> i % 101 == 0 }.sorted()
    val exposure = (0.7f / sorted[sorted.size * 99 / 100].coerceAtLeast(0.01f) / color.gains[1]).coerceIn(1f, 4f)

    IntStream.range(0, (format.height + STRIP - 1) / STRIP).parallel().forEach { strip ->
        val first = strip * STRIP
        val last = minOf(first + STRIP, format.height)
        // Sharpening needs two neighboring rows on each side.
        val top = maxOf(0, first - 2)
        val bottom = minOf(format.height, last + 2)
        val rgb = FloatArray((bottom - top) * format.width * 3)
        merger.mergeRows(top, bottom, rgb)
        val pixels = IntArray((bottom - top) * format.width) { i ->
            develop(rgb, i * 3, i % format.width, top + i / format.width, format, color, exposure)
        }
        sharpen(pixels, format.width)
        synchronized(bitmap) {
            bitmap.setPixels(pixels, (first - top) * format.width, format.width, 0, first, format.width, last - first)
        }
    }
    return bitmap
}

/** Restores contrast that the lens and the merge blur away. Differences near the noise level stay as they are. */
internal fun sharpen(pixels: IntArray, width: Int) {
    val luminance = FloatArray(pixels.size) { i ->
        val pixel = pixels[i]
        (54 * (pixel shr 16 and 255) + 183 * (pixel shr 8 and 255) + 19 * (pixel and 255)) / 256f
    }
    fun blur(from: FloatArray, i: Int, step: Int) =
        0.4026f * from[i] + 0.2442f * (from[i - step] + from[i + step]) + 0.0545f * (from[i - 2 * step] + from[i + 2 * step])
    val across = FloatArray(pixels.size) { i -> if (i % width in 2 until width - 2) blur(luminance, i, 1) else luminance[i] }
    for (y in 2 until pixels.size / width - 2) for (x in 2 until width - 2) {
        val i = y * width + x
        val detail = luminance[i] - blur(across, i, width)
        val change = (2.5f * detail * detail * detail / (detail * detail + 4f)).coerceIn(-40f, 40f).roundToInt()
        val pixel = pixels[i]
        val r = ((pixel shr 16 and 255) + change).coerceIn(0, 255)
        val g = ((pixel shr 8 and 255) + change).coerceIn(0, 255)
        val b = ((pixel and 255) + change).coerceIn(0, 255)
        pixels[i] = (255 shl 24) or (r shl 16) or (g shl 8) or b
    }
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
    // A gentle S-curve deepens shadows and color, which plain sRGB leaves pale.
    val toned = encoded + 0.4f * (encoded * encoded * (3 - 2 * encoded) - encoded)
    (toned * 255 + 0.5f).toInt().toByte()
}
