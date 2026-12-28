package com.acuityframe.app.burst

import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Learns how colors should change in each part of a photo from two small copies of it, [seen] and [wanted].
 * Corrections are kept apart by brightness and vividness in a bilateral grid, so they stop at edges, as in
 * Gharbi et al., "Deep Bilateral Learning for Real-Time Image Enhancement" (arXiv 1707.02880). Their network
 * predicts the corrections. Here the wanted photo exists, so they are measured.
 */
internal class LocalColor(seen: IntArray, wanted: IntArray, private val width: Int, private val height: Int) {
    private val columns = width / CELL + 2
    private val rows = height / CELL + 2
    private val gains: FloatArray

    init {
        fun light(pixels: IntArray) = Plane(width, height, FloatArray(pixels.size) { brightness(pixels[it]) }).pyramid()
        // The hand moves between the two photos. Differences in tone are treated as noise.
        val shift = align(light(seen), light(wanted), 1e-3f)

        var sums = FloatArray(rows * columns * CELL_SIZE * 2)
        for (y in 0 until height) for (x in 0 until width) {
            val sourceX = (x + shift.sample(shift.u, (x + 0.5f) / width, (y + 0.5f) / height)).roundToInt()
            val sourceY = (y + shift.sample(shift.v, (x + 0.5f) / width, (y + 0.5f) / height)).roundToInt()
            if (sourceX !in 0 until width || sourceY !in 0 until height) continue
            val from = seen[y * width + x]
            val to = wanted[sourceY * width + sourceX]
            // Larger differences mean that something moved, not that its color is wrong.
            if ((0..2).any { abs(channel(from, it) - channel(to, it)) >= 90 }) continue
            val cell = ((y + 0.5f) / CELL).roundToInt() * columns + ((x + 0.5f) / CELL).roundToInt()
            val level = (brightness(from) * LIGHTS).roundToInt() * (VIVIDS + 1) + (vividness(from) * VIVIDS).roundToInt()
            val slot = (cell * LEVELS_PER_CELL + level) * 6
            for (c in 0..2) {
                sums[slot + c] += channel(from, c).toFloat()
                sums[slot + 3 + c] += channel(to, c).toFloat()
            }
        }

        fun blur(count: Int, stride: Int) {
            val from = sums
            sums = FloatArray(from.size) { i ->
                val position = i / stride % count
                2 * from[i] + (if (position > 0) from[i - stride] else 0f) + (if (position < count - 1) from[i + stride] else 0f)
            }
        }
        blur(rows, columns * CELL_SIZE * 2)
        blur(columns, CELL_SIZE * 2)
        blur(LIGHTS + 1, (VIVIDS + 1) * 6)

        gains = FloatArray(sums.size / 2) { i ->
            val c = i % 3
            val slot = i / 3 * 6 + c
            val group = i / 3 / (VIVIDS + 1) * (VIVIDS + 1) * 6 + c
            // Neighboring vividness levels help a little, so none is left without a correction.
            fun total(offset: Int) = sums[slot + offset] + 0.05f * (0..VIVIDS).sumOf { sums[group + offset + it * 6].toDouble() }.toFloat()
            ((total(3) + 64) / (total(0) + 64)).coerceIn(0.4f, 2.5f)
        }
    }

    /** Corrects whole rows of a photo of size [fullWidth] x [fullHeight], starting at row [top]. */
    fun apply(pixels: IntArray, top: Int, fullWidth: Int, fullHeight: Int) {
        val rowGains = FloatArray(columns * CELL_SIZE)
        for (line in 0 until pixels.size / fullWidth) {
            val gridY = (top + line + 0.5f) * height / fullHeight / CELL
            val above = gridY.toInt()
            val fy = gridY - above
            for (i in rowGains.indices) {
                rowGains[i] = gains[above * rowGains.size + i] * (1 - fy) + gains[(above + 1) * rowGains.size + i] * fy
            }
            for (x in 0 until fullWidth) {
                val index = line * fullWidth + x
                val pixel = pixels[index]
                val gridX = (x + 0.5f) * width / fullWidth / CELL
                val left = gridX.toInt()
                val fx = gridX - left
                val light = brightness(pixel) * LIGHTS
                val dark = light.toInt().coerceAtMost(LIGHTS - 1)
                val fl = light - dark
                val vivid = vividness(pixel) * VIVIDS
                val dull = vivid.toInt().coerceAtMost(VIVIDS - 1)
                val fv = vivid - dull
                val slot = (left * LEVELS_PER_CELL + dark * (VIVIDS + 1) + dull) * 3
                var result = 255 shl 24
                for (c in 0..2) {
                    fun across(i: Int) = rowGains[i] * (1 - fx) + rowGains[i + CELL_SIZE] * fx
                    fun byVividness(i: Int) = across(i) * (1 - fv) + across(i + 3) * fv
                    val gain = byVividness(slot + c) * (1 - fl) + byVividness(slot + c + (VIVIDS + 1) * 3) * fl
                    result = result or ((channel(pixel, c) * gain + 0.5f).toInt().coerceAtMost(255) shl (16 - 8 * c))
                }
                pixels[index] = result
            }
        }
    }
}

/** Averages each block of a photo that [readRows] provides into one pixel of a [width] x [height] copy. */
internal fun shrink(
    fullWidth: Int, fullHeight: Int, width: Int, height: Int, readRows: (top: Int, count: Int) -> IntArray,
): IntArray {
    val small = IntArray(width * height)
    IntStream.range(0, height).parallel().forEach { y ->
        val top = y * fullHeight / height
        val count = maxOf(1, (y + 1) * fullHeight / height - top)
        val block = readRows(top, count)
        for (x in 0 until width) {
            val left = x * fullWidth / width
            val right = maxOf(left + 1, (x + 1) * fullWidth / width)
            var pixel = 255 shl 24
            for (c in 0..2) {
                var sum = 0
                for (row in 0 until count) for (i in left until right) sum += channel(block[row * fullWidth + i], c)
                pixel = pixel or (sum / (count * (right - left)) shl (16 - 8 * c))
            }
            small[y * width + x] = pixel
        }
    }
    return small
}

internal fun channel(pixel: Int, c: Int) = pixel shr (16 - 8 * c) and 255

internal fun brightness(pixel: Int) = (channel(pixel, 0) + channel(pixel, 1) + channel(pixel, 2)) / 765f

private fun vividness(pixel: Int): Float {
    val r = channel(pixel, 0)
    val g = channel(pixel, 1)
    val b = channel(pixel, 2)
    return ((maxOf(r, g, b) - minOf(r, g, b)) / 128f).coerceAtMost(1f)
}

private const val CELL = 8
private const val LIGHTS = 16
private const val VIVIDS = 4
private const val LEVELS_PER_CELL = (LIGHTS + 1) * (VIVIDS + 1)
private const val CELL_SIZE = LEVELS_PER_CELL * 3
