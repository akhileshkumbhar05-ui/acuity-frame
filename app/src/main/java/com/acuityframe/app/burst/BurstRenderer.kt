package com.acuityframe.app.burst

import android.graphics.Bitmap
import android.hardware.camera2.params.LensShadingMap
import java.util.stream.IntStream
import kotlin.math.pow
import kotlin.math.roundToInt

/** The camera's own color decisions for the reference frame. [toSrgb] is row-major. */
internal class ColorRendering(val gains: FloatArray, val toSrgb: FloatArray, val shading: LensShadingMap?)

/**
 * Turns merged sensor data into an sRGB picture, with sharpening that a single frame would be too noisy for.
 * Brightness and color follow [phone], the phone's own photo from the same burst, at any size but the same way up.
 */
internal fun renderBurst(merger: BurstMerger, format: RawFormat, reported: ColorRendering, phone: Bitmap?): Bitmap {
    val bitmap = Bitmap.createBitmap(format.width, format.height, Bitmap.Config.ARGB_8888)
    // shortcut: one tone curve per color for the whole photo, use local tone mapping once highlights matter.
    val (color, tones) = if (phone != null) followPhone(merger, format, reported, phone) else reported to plainTones(merger, reported)

    IntStream.range(0, (format.height + STRIP - 1) / STRIP).parallel().forEach { strip ->
        val first = strip * STRIP
        val last = minOf(first + STRIP, format.height)
        // Sharpening needs two neighboring rows on each side.
        val top = maxOf(0, first - 2)
        val bottom = minOf(format.height, last + 2)
        val rgb = FloatArray((bottom - top) * format.width * 3)
        merger.mergeRows(top, bottom, rgb)
        val pixels = IntArray((bottom - top) * format.width) { i ->
            var pixel = 255 shl 24
            develop(rgb, i * 3, i % format.width, top + i / format.width, format, color) { channel, level ->
                pixel = pixel or (tones[channel][level] shl (16 - 8 * channel))
            }
            pixel
        }
        sharpen(pixels, format.width)
        synchronized(bitmap) {
            bitmap.setPixels(pixels, (first - top) * format.width, format.width, 0, first, format.width, last - first)
        }
    }
    return bitmap
}

private fun followPhone(
    merger: BurstMerger, format: RawFormat, reported: ColorRendering, phone: Bitmap,
): Pair<ColorRendering, List<IntArray>> {
    val pixels = IntArray(phone.width * phone.height)
    phone.getPixels(pixels, 0, phone.width, 0, 0, phone.width, phone.height)
    val rows = (32 until format.height step 64).associateWith { y ->
        FloatArray(format.width * 3).also { merger.mergeRows(y, y + 1, it) }
    }

    // Averages over short runs hide small shifts between the two photos.
    val runs = rows.size * (format.width / RUN)
    val seen = FloatArray(runs * 3)
    val wanted = FloatArray(runs * 3)
    var run = 0
    for ((y, row) in rows) for (left in 0..format.width - RUN step RUN) {
        for (x in left until left + RUN) develop(row, x * 3, x, y, format, reported) { channel, level ->
            seen[run + channel] += level / (LEVELS - 1f) / RUN
        }
        val first = left * phone.width / format.width
        val last = maxOf(first + 1, (left + RUN) * phone.width / format.width)
        for (x in first until last) {
            val pixel = pixels[y * phone.height / format.height * phone.width + x]
            for (channel in 0..2) wanted[run + channel] += LINEAR[pixel shr (16 - 8 * channel) and 255] / (last - first)
        }
        run += 3
    }
    val fit = fitColor(seen, wanted)
    val m = reported.toSrgb
    val color = ColorRendering(reported.gains, FloatArray(9) { i ->
        (0..2).sumOf { (fit[i / 3 * 3 + it] * m[it * 3 + i % 3]).toDouble() }.toFloat()
    }, reported.shading)

    val levels = List(3) { IntArray(LEVELS) }
    for ((y, row) in rows) for (x in 0 until format.width) {
        develop(row, x * 3, x, y, format, color) { channel, level -> levels[channel][level]++ }
    }
    return color to List(3) { channel ->
        val counts = IntArray(256)
        for (pixel in pixels) counts[pixel shr (16 - 8 * channel) and 255]++
        matchTone(levels[channel], counts)
    }
}

/** The row-major matrix that best turns linear colors [seen] into the hues of [wanted], ignoring brightness. */
internal fun fitColor(seen: FloatArray, wanted: FloatArray): FloatArray {
    val a = DoubleArray(9)
    val b = DoubleArray(9)
    var count = 0
    for (i in seen.indices step 3) {
        val brightest = maxOf(seen[i], seen[i + 1], seen[i + 2])
        val target = maxOf(wanted[i], wanted[i + 1], wanted[i + 2])
        // Clipped or nearly black samples say little about color.
        if (brightest !in 0.002f..0.9f || target !in 0.01f..0.9f) continue
        val seenSum = seen[i] + seen[i + 1] + seen[i + 2]
        val wantedSum = wanted[i] + wanted[i + 1] + wanted[i + 2]
        // Strong colors count more, or a small red object would be outvoted by gray walls.
        val strength = (brightest - minOf(seen[i], seen[i + 1], seen[i + 2])) / seenSum
        val weight = 1.0 + 100 * strength * strength
        for (row in 0..2) for (column in 0..2) {
            a[row * 3 + column] += weight * seen[i + row] / seenSum * seen[i + column] / seenSum
            b[row * 3 + column] += weight * wanted[i + row] / wantedSum * seen[i + column] / seenSum
        }
        count++
    }
    // A slight pull toward no change keeps scenes with few colors stable. Blue needs a stronger one,
    // or correcting red without any blue in view turns blue into turquoise.
    for (i in 0..8 step 4) {
        val pull = (if (i == 8) 0.02 else 1e-3) * (count + 1)
        a[i] += pull
        b[i] += pull
    }
    fun cofactor(row: Int, column: Int): Double {
        val r1 = (row + 1) % 3 * 3
        val r2 = (row + 2) % 3 * 3
        val c1 = (column + 1) % 3
        val c2 = (column + 2) % 3
        return a[r1 + c1] * a[r2 + c2] - a[r1 + c2] * a[r2 + c1]
    }
    val determinant = (0..2).sumOf { a[it] * cofactor(0, it) }
    // [a] is symmetric, so its inverse is its cofactors over the determinant.
    return FloatArray(9) { i -> ((0..2).sumOf { b[i / 3 * 3 + it] * cofactor(it, i % 3) } / determinant).toFloat() }
}

/** Maps each linear level so that levels [seen] become as common as the 8-bit values [wanted]. */
internal fun matchTone(seen: IntArray, wanted: IntArray): IntArray {
    // Steps are even to the eye here, so smoothing treats shadows and highlights alike.
    val bins = LongArray(BINS)
    for (level in seen.indices) bins[SRGB_BIN[level]] += seen[level].toLong()
    val seenTotal = bins.sum()
    val wantedTotal = wanted.sumOf { it.toLong() }
    var below = 0L
    var value = 0
    var wantedBelow = wanted[0].toLong()
    val matched = IntArray(BINS) { bin ->
        val middle = below + bins[bin] / 2
        below += bins[bin]
        while (value < 255 && wantedBelow * seenTotal <= middle * wantedTotal) wantedBelow += wanted[++value]
        value
    }
    // Smoothing keeps gaps in either photo from turning into visible steps.
    val smooth = IntArray(BINS) { bin ->
        (-SMOOTHING..SMOOTHING).sumOf { matched[(bin + it).coerceIn(0, BINS - 1)] } / (2 * SMOOTHING + 1)
    }
    return IntArray(seen.size) { smooth[SRGB_BIN[it]] }
}

/** Used only when the phone's own photo never arrived. */
private fun plainTones(merger: BurstMerger, color: ColorRendering): List<IntArray> {
    val sorted = merger.reference.data.filterIndexed { i, _ -> i % 101 == 0 }.sorted()
    val exposure = (0.8f / sorted[sorted.size * 99 / 100].coerceAtLeast(0.01f) / color.gains[1]).coerceIn(1f, 4f)
    val tone = IntArray(LEVELS) { SRGB_BIN[(it * exposure).toInt().coerceAtMost(LEVELS - 1)] * 255 / (BINS - 1) }
    return List(3) { tone }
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

private inline fun develop(
    rgb: FloatArray, offset: Int, x: Int, y: Int, format: RawFormat, color: ColorRendering,
    write: (channel: Int, level: Int) -> Unit,
) {
    // Clipped sensor pixels must reach 1 in every channel, or highlights turn pink.
    val r = (rgb[offset] * color.gains[0] * shade(color.shading, 0, x, y, format)).coerceIn(0f, 1f)
    val g = (rgb[offset + 1] * color.gains[1] * shade(color.shading, 1, x, y, format)).coerceIn(0f, 1f)
    val b = (rgb[offset + 2] * color.gains[2] * shade(color.shading, 3, x, y, format)).coerceIn(0f, 1f)
    val m = color.toSrgb
    for (channel in 0..2) {
        val linear = m[channel * 3] * r + m[channel * 3 + 1] * g + m[channel * 3 + 2] * b
        write(channel, (linear.coerceIn(0f, 1f) * (LEVELS - 1) + 0.5f).toInt())
    }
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

private const val STRIP = 64
private const val LEVELS = 1 shl 14
private const val BINS = 1024
private const val RUN = 64
private const val SMOOTHING = 24
private val SRGB_BIN = IntArray(LEVELS) {
    val linear = it / (LEVELS - 1f)
    val encoded = if (linear <= 0.0031308f) 12.92f * linear else 1.055f * linear.pow(1 / 2.4f) - 0.055f
    (encoded * (BINS - 1)).roundToInt().coerceAtMost(BINS - 1)
}
private val LINEAR = FloatArray(256) {
    val encoded = it / 255f
    if (encoded <= 0.04045f) encoded / 12.92f else ((encoded + 0.055f) / 1.055f).pow(2.4f)
}
