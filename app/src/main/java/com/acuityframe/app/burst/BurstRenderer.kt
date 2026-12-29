package com.acuityframe.app.burst

import android.graphics.Bitmap
import android.hardware.camera2.params.LensShadingMap
import java.util.stream.IntStream
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The camera's own color decisions for the reference frame. [toSrgb] is row-major.
 * [shading] covers the whole sensor, and the picture is the middle [across] and [down] share of it.
 */
internal class ColorRendering(
    val gains: FloatArray, val toSrgb: FloatArray, val shading: LensShadingMap?, val across: Float, val down: Float,
)

/**
 * Turns merged sensor data into an sRGB picture, with sharpening that a single frame would be too noisy for.
 * Brightness and color follow [phone], the phone's own photo from the same burst, at about half size and the same way up.
 */
internal fun renderBurst(merger: BurstMerger, format: RawFormat, color: ColorRendering, phone: Bitmap?): Bitmap {
    val width = merger.width
    val height = merger.height
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val tones = if (phone != null) phoneTones(merger, color, phone) else plainTones(merger, color)
    val surroundings = merger.surroundings()
    // How much of its red, green and blue each pixel keeps, out of 255, once detail in the highlights is restored.
    val kept = ByteArray(width * height * 3)
    // Blur from the lens and sensor covers more pixels on a finer grid.
    val reach = width / format.width

    IntStream.range(0, (height + STRIP - 1) / STRIP).parallel().forEach { strip ->
        val first = strip * STRIP
        val last = minOf(first + STRIP, height)
        // Sharpening needs neighboring rows on each side.
        val top = maxOf(0, first - 2 * reach)
        val bottom = minOf(height, last + 2 * reach)
        val rgb = FloatArray((bottom - top) * width * 3)
        merger.mergeRows(top, bottom, rgb)
        val pixels = IntArray((bottom - top) * width) { i ->
            var pixel = 255 shl 24
            develop(rgb, i * 3, i % width, top + i / width, merger, color) { channel, level ->
                pixel = pixel or (tones[channel][level] shl (16 - 8 * channel))
            }
            pixel
        }
        val noise = FloatArray(pixels.size) { i ->
            // Green carries most of the brightness.
            val level = rgb[i * 3 + 1]
            val gain = color.gains[1] * shade(color, 1, i % width, top + i / width, merger) * (LEVELS - 1)
            val spread = gain * sqrt(format.noiseVariance(level) / merger.samples)
            // Four deviations each way, because tones are whole numbers.
            fun tone(offset: Float) = tones[1][(level * gain + offset).toInt().coerceIn(0, LEVELS - 1)]
            (tone(4 * spread) - tone(-4 * spread)) / 8f
        }
        sharpen(pixels, width, noise, reach)
        for (y in first until last) for (x in 0 until width) {
            val i = ((y - top) * width + x) * 3
            fun ratio(channel: Int): Float {
                val around = surroundings[channel]
                return rgb[i + channel] / around.at((x + 0.5f) / width * around.width - 0.5f, (y + 0.5f) / height * around.height - 0.5f)
            }
            var green = 0
            develop(rgb, i, x, y, merger, color) { channel, level -> if (channel == 1) green = level }
            val share = highlightShare(ratio(1), green, tones[1])
            develop(rgb, i, x, y, merger, color) { channel, level ->
                val keep = if (share == 0f) 1f else highlightDetail(ratio(channel), level, tones[channel], share)
                kept[(y * width + x) * 3 + channel] = (255 * keep).toInt().toByte()
            }
        }
        synchronized(bitmap) {
            bitmap.setPixels(pixels, (first - top) * width, width, 0, first, width, last - first)
        }
    }
    if (phone != null) matchLocally(bitmap, phone)
    // Last, because the phone's photo has often lost this detail and matching it would remove it again.
    IntStream.range(0, height).parallel().forEach { y ->
        val row = IntArray(width)
        synchronized(bitmap) { bitmap.getPixels(row, 0, width, 0, y, width, 1) }
        for (x in 0 until width) {
            var pixel = 255 shl 24
            for (c in 0..2) {
                val keep = kept[(y * width + x) * 3 + c].toInt() and 255
                pixel = pixel or (channel(row[x], c) * keep / 255 shl (16 - 8 * c))
            }
            row[x] = pixel
        }
        synchronized(bitmap) { bitmap.setPixels(row, 0, width, 0, y, width, 1) }
    }
    return bitmap
}

/** Gives every part of [bitmap] the brightness, color and at least the contrast it has in [phone], and keeps its detail. */
private fun matchLocally(bitmap: Bitmap, phone: Bitmap) {
    val width = bitmap.width
    val height = bitmap.height
    fun rows(top: Int, count: Int) =
        IntArray(count * width).also { bitmap.getPixels(it, 0, width, 0, top, width, count) }
    val halfWidth = phone.width
    val halfHeight = phone.height
    val seen = shrink(width, height, halfWidth, halfHeight, ::rows)
    val wanted = IntArray(seen.size).also { phone.getPixels(it, 0, halfWidth, 0, 0, halfWidth, halfHeight) }
    fun small(pixels: IntArray) = shrink(halfWidth, halfHeight, halfWidth / 4, halfHeight / 4) { top, count ->
        pixels.copyOfRange(top * halfWidth, (top + count) * halfWidth)
    }
    val local = LocalColor(small(seen), small(wanted), halfWidth / 4, halfHeight / 4)
    local.apply(seen, 0, halfWidth, halfHeight)
    val contrast = LocalContrast(seen, wanted, halfWidth, halfHeight)
    IntStream.range(0, (height + STRIP - 1) / STRIP).parallel().forEach { strip ->
        val top = strip * STRIP
        val pixels = rows(top, minOf(STRIP, height - top))
        local.apply(pixels, top, width, height)
        contrast.apply(pixels, top, width, height)
        synchronized(bitmap) { bitmap.setPixels(pixels, 0, width, 0, top, width, pixels.size / width) }
    }
}

private fun phoneTones(merger: BurstMerger, color: ColorRendering, phone: Bitmap): List<IntArray> {
    val seen = List(3) { IntArray(LEVELS) }
    val row = FloatArray(merger.width * 3)
    for (y in 32 until merger.height step 64) {
        merger.mergeRows(y, y + 1, row)
        for (x in 0 until merger.width) develop(row, x * 3, x, y, merger, color) { channel, level -> seen[channel][level]++ }
    }
    val pixels = IntArray(phone.width * phone.height)
    phone.getPixels(pixels, 0, phone.width, 0, 0, phone.width, phone.height)
    return List(3) { channel ->
        val wanted = IntArray(256)
        for (pixel in pixels) wanted[pixel shr (16 - 8 * channel) and 255]++
        matchTone(seen[channel], wanted)
    }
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

/**
 * How much the tones around a pixel need help, from 0 to 1. Tones close to white squeeze differences until pale
 * print disappears, while eyes adapt to each area. [ratio] is the pixel's light compared with the area around it,
 * and [level] is its position in [tone].
 */
internal fun highlightShare(ratio: Float, level: Int, tone: IntArray): Float {
    // Noise can push the darkest pixels to zero or below.
    if (ratio <= 0 || level == 0) return 0f
    return ((around(ratio, level, tone) - 225) / 20f).coerceIn(0f, 1f)
}

/** How much of one color a pixel keeps so that it differs from the area around it as much as it really does. */
internal fun highlightDetail(ratio: Float, level: Int, tone: IntArray, share: Float): Float {
    if (ratio >= 1) return 1f
    if (ratio <= 0 || tone[level] == 0) return 1f
    val shown = tone[level].toFloat() / around(ratio, level, tone)
    return 1 - share * (1 - ((ratio + 0.02f).pow(0.8f) / shown).coerceAtMost(1f))
}

private fun around(ratio: Float, level: Int, tone: IntArray) = tone[(level / ratio).toInt().coerceIn(0, tone.size - 1)]

/** Used only when the phone's own photo never arrived. */
private fun plainTones(merger: BurstMerger, color: ColorRendering): List<IntArray> {
    val sorted = merger.reference.data.filterIndexed { i, _ -> i % 101 == 0 }.sorted()
    val exposure = (0.8f / sorted[sorted.size * 99 / 100].coerceAtLeast(0.01f) / color.gains[1]).coerceIn(1f, 4f * HEADROOM)
    val tone = IntArray(LEVELS) { SRGB_BIN[(it * exposure).toInt().coerceAtMost(LEVELS - 1)] * 255 / (BINS - 1) }
    return List(3) { tone }
}

/**
 * Restores contrast that the lens and the merge blur away, and calms differences that are likely noise.
 * [noise] is the expected standard deviation of each pixel, in the same steps as its color.
 * [reach] is the distance between the pixels it compares.
 */
internal fun sharpen(pixels: IntArray, width: Int, noise: FloatArray, reach: Int = 1) {
    val luminance = FloatArray(pixels.size) { i ->
        val pixel = pixels[i]
        (54 * (pixel shr 16 and 255) + 183 * (pixel shr 8 and 255) + 19 * (pixel and 255)) / 256f
    }
    fun blur(from: FloatArray, i: Int, step: Int) =
        0.4026f * from[i] + 0.2442f * (from[i - step] + from[i + step]) + 0.0545f * (from[i - 2 * step] + from[i + 2 * step])
    val across = FloatArray(pixels.size) { i -> if (i % width in 2 * reach until width - 2 * reach) blur(luminance, i, reach) else luminance[i] }
    for (y in 2 * reach until pixels.size / width - 2 * reach) for (x in 2 * reach until width - 2 * reach) {
        val i = y * width + x
        val detail = luminance[i] - blur(across, i, reach * width)
        val certainty = detail * detail / (detail * detail + 5 * noise[i] * noise[i] + 0.2f)
        val change = (detail * (3.1f * certainty * certainty - 0.6f)).coerceIn(-40f, 40f).roundToInt()
        val pixel = pixels[i]
        val r = ((pixel shr 16 and 255) + change).coerceIn(0, 255)
        val g = ((pixel shr 8 and 255) + change).coerceIn(0, 255)
        val b = ((pixel and 255) + change).coerceIn(0, 255)
        pixels[i] = (255 shl 24) or (r shl 16) or (g shl 8) or b
    }
}

private inline fun develop(
    rgb: FloatArray, offset: Int, x: Int, y: Int, merger: BurstMerger, color: ColorRendering,
    write: (channel: Int, level: Int) -> Unit,
) {
    // Clipped sensor pixels must reach 1 in every channel, or highlights turn pink.
    val r = (rgb[offset] * color.gains[0] * shade(color, 0, x, y, merger)).coerceIn(0f, 1f)
    val g = (rgb[offset + 1] * color.gains[1] * shade(color, 1, x, y, merger)).coerceIn(0f, 1f)
    val b = (rgb[offset + 2] * color.gains[2] * shade(color, 3, x, y, merger)).coerceIn(0f, 1f)
    val m = color.toSrgb
    for (channel in 0..2) {
        val linear = m[channel * 3] * r + m[channel * 3 + 1] * g + m[channel * 3 + 2] * b
        write(channel, (linear.coerceIn(0f, 1f) * (LEVELS - 1) + 0.5f).toInt())
    }
}

private fun shade(color: ColorRendering, channel: Int, x: Int, y: Int, merger: BurstMerger): Float {
    val map = color.shading ?: return 1f
    fun onSensor(position: Int, size: Int, share: Float) = 0.5f + (position.toFloat() / (size - 1) - 0.5f) * share
    val column = onSensor(x, merger.width, color.across) * (map.columnCount - 1)
    val row = onSensor(y, merger.height, color.down) * (map.rowCount - 1)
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
private const val SMOOTHING = 24
private val SRGB_BIN = IntArray(LEVELS) {
    val linear = it / (LEVELS - 1f)
    val encoded = if (linear <= 0.0031308f) 12.92f * linear else 1.055f * linear.pow(1 / 2.4f) - 0.055f
    (encoded * (BINS - 1)).roundToInt().coerceAtMost(BINS - 1)
}
