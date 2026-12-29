package com.acuityframe.app.burst

import android.graphics.Bitmap
import android.hardware.camera2.params.LensShadingMap
import java.util.stream.IntStream
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The camera's own color decisions for the reference frame. [toSrgb] is row-major.
 * [shading] covers the whole sensor. The picture starts at the [left] and [top] share of it and is [across] by [down] large.
 */
internal class ColorRendering(
    val gains: FloatArray, val toSrgb: FloatArray, shading: LensShadingMap?,
    val left: Float, val top: Float, val across: Float, val down: Float,
) {
    val columns = shading?.columnCount ?: 0
    val rows = shading?.rowCount ?: 0

    /** Four for each place, because asking the map for one at a time is slow. */
    val factors = FloatArray(shading?.gainFactorCount ?: 0).also { shading?.copyGainFactors(it, 0) }
}

/**
 * Turns merged sensor data into an sRGB picture, with sharpening that a single frame would be too noisy for.
 * Brightness and color follow [phone], the phone's own photo from the same burst, at about half size and the same way up.
 */
internal fun renderBurst(merger: BurstMerger, format: RawFormat, color: ColorRendering, phone: Bitmap?): Bitmap {
    val width = merger.width
    val height = merger.height
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val levels = ShortArray(width * height * 3)
    val spread = FloatArray(width * height)
    IntStream.range(0, (height + STRIP - 1) / STRIP).parallel().forEach { strip ->
        val first = strip * STRIP
        val last = minOf(first + STRIP, height)
        val rgb = FloatArray((last - first) * width * 3)
        merger.mergeRows(first, last, rgb)
        for (i in 0 until (last - first) * width) {
            val x = i % width
            val y = first + i / width
            val to = first * width + i
            develop(rgb, i * 3, x, y, merger, color) { channel, level -> levels[to * 3 + channel] = level.toShort() }
            // Green carries most of the brightness.
            spread[to] = color.gains[1] * shade(color, 1, x, y, merger) * (LEVELS - 1) *
                sqrt(format.noiseVariance(rgb[i * 3 + 1]) / merger.samples)
        }
    }
    val tones = if (phone != null) phoneTones(levels, width, phone) else plainTones(merger, color)
    // How much of its red, green and blue each pixel keeps, out of 255, once pale print is restored.
    val kept = ByteArray(width * height * 3)
    // Blur from the lens and sensor covers more pixels on a finer grid.
    val reach = width / format.width

    IntStream.range(0, (height + STRIP - 1) / STRIP).parallel().forEach { strip ->
        val first = strip * STRIP
        val last = minOf(first + STRIP, height)
        // Sharpening and finding the paper behind print need neighboring rows on each side.
        val margin = MARGIN * reach
        val top = maxOf(0, first - margin)
        val bottom = minOf(height, last + margin)
        val from = top * width
        val pixels = IntArray((bottom - top) * width) { i ->
            var pixel = 255 shl 24
            for (c in 0..2) pixel = pixel or (tones[c][levels[(from + i) * 3 + c].toInt()] shl (16 - 8 * c))
            pixel
        }
        val noise = FloatArray(pixels.size) { i ->
            // Four deviations each way, because tones are whole numbers.
            fun tone(offset: Float) = tones[1][(levels[(from + i) * 3 + 1] + offset).toInt().coerceIn(0, LEVELS - 1)]
            (tone(4 * spread[from + i]) - tone(-4 * spread[from + i])) / 8f
        }
        sharpen(pixels, width, noise, reach)
        keepPalePrint(levels.copyOfRange(from * 3, bottom * width * 3), width, spread.copyOfRange(from, bottom * width), tones, reach)
            .copyInto(kept, first * width * 3, (first - top) * width * 3, (last - top) * width * 3)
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
    // The first pass separates faint shapes from dark surroundings, so that the second can treat them differently.
    val local = List(2) {
        LocalColor(small(seen), small(wanted), halfWidth / 4, halfHeight / 4).also { it.apply(seen, 0, halfWidth, halfHeight) }
    }
    val contrast = LocalContrast(seen, wanted, halfWidth, halfHeight)
    IntStream.range(0, (height + STRIP - 1) / STRIP).parallel().forEach { strip ->
        val top = strip * STRIP
        val pixels = rows(top, minOf(STRIP, height - top))
        local.forEach { it.apply(pixels, top, width, height) }
        contrast.apply(pixels, top, width, height)
        synchronized(bitmap) { bitmap.setPixels(pixels, 0, width, 0, top, width, pixels.size / width) }
    }
}

private fun phoneTones(levels: ShortArray, width: Int, phone: Bitmap): List<IntArray> {
    val seen = List(3) { IntArray(LEVELS) }
    for (row in 32 * width * 3 until levels.size step 64 * width * 3) {
        for (i in 0 until width * 3) seen[i % 3][levels[row + i].toInt()]++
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
 * How much of its red, green and blue each pixel keeps, out of 255, so that pale print on white stays readable.
 * Tones close to white squeeze differences until they disappear, while eyes adapt to each area.
 * [levels] are positions in [tones], three for each pixel, and [noise] is their expected standard deviation.
 */
internal fun keepPalePrint(levels: ShortArray, width: Int, noise: FloatArray, tones: List<IntArray>, reach: Int): ByteArray {
    val kept = ByteArray(levels.size)
    val height = noise.size / width
    // Several strips are in memory at once, so this works on a small part at a time.
    for (start in 0 until width step TILE) {
        val end = minOf(start + TILE, width)
        val left = maxOf(0, start - MARGIN * reach)
        val across = minOf(width, end + MARGIN * reach) - left
        fun whole(i: Int) = i / across * width + left + i % across
        val part = keepPalePrint(
            IntArray(across * height * 3) { levels[whole(it / 3) * 3 + it % 3].toInt() }, across,
            FloatArray(across * height) { noise[whole(it)] }, tones, reach,
        )
        for (y in 0 until height) {
            val row = (y * across - left) * 3
            part.copyInto(kept, (y * width + start) * 3, row + start * 3, row + end * 3)
        }
    }
    return kept
}

private fun keepPalePrint(levels: IntArray, width: Int, noise: FloatArray, tones: List<IntArray>, reach: Int): ByteArray {
    val kept = ByteArray(levels.size) { -1 }
    if (levels.indices.none { it % 3 == 1 && tones[1][levels[it]] > PALE }) return kept
    val soft = List(3) { c -> blurred(FloatArray(levels.size / 3) { levels[it * 3 + c].toFloat() }, width, reach) }
    // The paper between and behind thin strokes. Unlike an average it holds no ink, and it keeps real edges in place.
    val paper = soft.map { spread(spread(it, width, reach, ::maxOf), width, reach, ::minOf) }
    for (i in noise.indices) {
        val share = ((tones[1][paper[1][i].toInt()] - PALE) / 20f).coerceIn(0f, 1f)
        if (share == 0f) continue
        fun detail(c: Int) = levels[i * 3 + c] - soft[c][i]
        // Judged on all colors together, because noise rarely hits them all and print does.
        val all = (detail(0) + 2 * detail(1) + detail(2)) / 4
        val certainty = all * all / (all * all + 5 * noise[i] * noise[i] + 1)
        for (c in 0..2) {
            val level = levels[i * 3 + c]
            val behind = paper[c][i].coerceAtLeast(1f)
            // The lens spreads thin strokes into the paper, so most of their darkness has to be put back.
            // At plain edges the paper is as dark as the pixel, and nothing is added.
            val ink = (INK * certainty * detail(c)).coerceAtLeast(-INK * (behind - soft[c][i]))
            val ratio = ((soft[c][i] + certainty * detail(c) + ink + 3 * noise[i]) / behind).coerceIn(0f, 1f)
            val shown = tones[c][level] / tones[c][behind.toInt()].coerceAtLeast(1).toFloat()
            if (shown > 0) kept[i * 3 + c] = (255 * (1 - share * (1 - (ratio.pow(0.8f) / shown).coerceAtMost(1f)))).toInt().toByte()
        }
    }
    return kept
}

/** Combines each value with its neighbors up to [PAPER] sensor pixels away in a square. */
private inline fun spread(from: FloatArray, width: Int, reach: Int, pick: (Float, Float) -> Float): FloatArray {
    val across = from.copyOf()
    for (i in from.indices) {
        val x = i % width
        for (k in reach..PAPER * reach step reach) {
            if (x >= k) across[i] = pick(across[i], from[i - k])
            if (x + k < width) across[i] = pick(across[i], from[i + k])
        }
    }
    val both = across.copyOf()
    for (k in reach * width..PAPER * reach * width step reach * width) {
        for (i in k until from.size) both[i] = pick(both[i], across[i - k])
        for (i in 0 until from.size - k) both[i] = pick(both[i], across[i + k])
    }
    return both
}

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
    val soft = blurred(luminance, width, reach)
    for (y in 2 * reach until pixels.size / width - 2 * reach) for (x in 2 * reach until width - 2 * reach) {
        val i = y * width + x
        val detail = luminance[i] - soft[i]
        val certainty = detail * detail / (detail * detail + 5 * noise[i] * noise[i] + 0.2f)
        val change = (detail * (3.1f * certainty * certainty - 0.6f)).coerceIn(-40f, 40f).roundToInt()
        val pixel = pixels[i]
        val r = ((pixel shr 16 and 255) + change).coerceIn(0, 255)
        val g = ((pixel shr 8 and 255) + change).coerceIn(0, 255)
        val b = ((pixel and 255) + change).coerceIn(0, 255)
        pixels[i] = (255 shl 24) or (r shl 16) or (g shl 8) or b
    }
}

/** Averages pixels [reach] apart. Values near the edges stay as they are. */
private fun blurred(from: FloatArray, width: Int, reach: Int): FloatArray {
    fun blur(values: FloatArray, i: Int, step: Int) =
        0.4026f * values[i] + 0.2442f * (values[i - step] + values[i + step]) + 0.0545f * (values[i - 2 * step] + values[i + 2 * step])
    val across = FloatArray(from.size) { i -> if (i % width in 2 * reach until width - 2 * reach) blur(from, i, reach) else from[i] }
    val rows = 2 * reach until from.size / width - 2 * reach
    return FloatArray(from.size) { i ->
        if (i / width in rows && i % width in 2 * reach until width - 2 * reach) blur(across, i, reach * width) else from[i]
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
    if (color.columns == 0) return 1f
    val column = (color.left + x.toFloat() / (merger.width - 1) * color.across) * (color.columns - 1)
    val row = (color.top + y.toFloat() / (merger.height - 1) * color.down) * (color.rows - 1)
    val left = column.toInt()
    val top = row.toInt()
    val right = minOf(left + 1, color.columns - 1)
    val bottom = minOf(top + 1, color.rows - 1)
    val fx = column - left
    val fy = row - top
    fun factor(column: Int, row: Int) = color.factors[(row * color.columns + column) * 4 + channel]
    return (factor(left, top) * (1 - fx) + factor(right, top) * fx) * (1 - fy) +
        (factor(left, bottom) * (1 - fx) + factor(right, bottom) * fx) * fy
}

private const val STRIP = 64
private const val TILE = 256

/** Print needs help where the paper behind it is brighter than this. */
private const val PALE = 225

// shortcut: finds the paper around strokes up to 8 sensor pixels wide, search further if bold pale print fades.
private const val PAPER = 4
private const val INK = 3f
private const val MARGIN = 2 + 2 * PAPER
private const val LEVELS = 1 shl 14
private const val BINS = 1024
private const val SMOOTHING = 24
private val SRGB_BIN = IntArray(LEVELS) {
    val linear = it / (LEVELS - 1f)
    val encoded = if (linear <= 0.0031308f) 12.92f * linear else 1.055f * linear.pow(1 / 2.4f) - 0.055f
    (encoded * (BINS - 1)).roundToInt().coerceAtMost(BINS - 1)
}
