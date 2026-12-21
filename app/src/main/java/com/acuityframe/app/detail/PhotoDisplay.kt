package com.acuityframe.app.detail

import kotlin.math.abs
import kotlin.math.roundToInt

internal data class PixelSize(val width: Int, val height: Int) {
    fun fitWithin(view: PixelSize): PixelSize {
        val scale = minOf(1.0, view.width.toDouble() / width, view.height.toDouble() / height)
        return PixelSize(
            (width * scale).roundToInt().coerceAtLeast(1),
            (height * scale).roundToInt().coerceAtLeast(1),
        )
    }
}

/** Averages the exact source coverage of each destination pixel. */
internal fun areaResample(source: PixelSize, output: PixelSize, readRow: (Int, IntArray) -> Unit): IntArray {
    require(output.width in 1..source.width && output.height in 1..source.height)
    val result = IntArray(output.width * output.height)
    val sourceRow = IntArray(source.width)
    if (source == output) {
        for (y in 0 until source.height) {
            readRow(y, sourceRow)
            sourceRow.copyInto(result, y * source.width)
        }
        return result
    }

    val horizontal = IntArray(output.width)
    val red = IntArray(output.width)
    val green = IntArray(output.width)
    val blue = IntArray(output.width)
    var cachedRow = -1
    for (y in 0 until output.height) {
        red.fill(0)
        green.fill(0)
        blue.fill(0)
        val top = y * source.height
        val bottom = top + source.height
        for (sourceY in top / output.height..(bottom - 1) / output.height) {
            if (sourceY != cachedRow) {
                readRow(sourceY, sourceRow)
                resampleRow(sourceRow, horizontal)
                cachedRow = sourceY
            }
            val weight = minOf(bottom, (sourceY + 1) * output.height) - maxOf(top, sourceY * output.height)
            for (x in horizontal.indices) {
                val pixel = horizontal[x]
                red[x] += redOf(pixel) * weight
                green[x] += greenOf(pixel) * weight
                blue[x] += blueOf(pixel) * weight
            }
        }
        val round = source.height / 2
        for (x in 0 until output.width) {
            result[y * output.width + x] = rgb(
                (red[x] + round) / source.height,
                (green[x] + round) / source.height,
                (blue[x] + round) / source.height,
            )
        }
    }
    return result
}

private fun resampleRow(source: IntArray, output: IntArray) {
    for (x in output.indices) {
        val left = x * source.size
        val right = left + source.size
        var red = 0
        var green = 0
        var blue = 0
        for (sourceX in left / output.size..(right - 1) / output.size) {
            val weight = minOf(right, (sourceX + 1) * output.size) - maxOf(left, sourceX * output.size)
            val pixel = source[sourceX]
            red += redOf(pixel) * weight
            green += greenOf(pixel) * weight
            blue += blueOf(pixel) * weight
        }
        val round = source.size / 2
        output[x] = rgb((red + round) / source.size, (green + round) / source.size, (blue + round) / source.size)
    }
}

/** Boosts nearby luminance differences mildly without shifting hue or clipping channels. */
internal fun clarifyEdges(pixels: IntArray, size: PixelSize) {
    val luminance = ByteArray(pixels.size) { i ->
        val pixel = pixels[i]
        ((54 * redOf(pixel) + 183 * greenOf(pixel) + 19 * blueOf(pixel)) shr 8).toByte()
    }
    fun luminanceAt(index: Int) = luminance[index].toInt() and 255

    for (y in 1 until size.height - 1) {
        for (x in 1 until size.width - 1) {
            val index = y * size.width + x
            val nearby = (
                luminanceAt(index - size.width) + luminanceAt(index + size.width) +
                    luminanceAt(index - 1) + luminanceAt(index + 1) + 2
                ) / 4
            val contrast = luminanceAt(index) - nearby
            if (abs(contrast) < 5) continue
            val pixel = pixels[index]
            val red = redOf(pixel)
            val green = greenOf(pixel)
            val blue = blueOf(pixel)
            val adjustment = (contrast * 3 / 4).coerceIn(-18, 18)
                .coerceIn(-minOf(red, green, blue), 255 - maxOf(red, green, blue))
            pixels[index] = rgb(red + adjustment, green + adjustment, blue + adjustment)
        }
    }
}

private fun redOf(pixel: Int) = pixel ushr 16 and 255
private fun greenOf(pixel: Int) = pixel ushr 8 and 255
private fun blueOf(pixel: Int) = pixel and 255
private fun rgb(red: Int, green: Int, blue: Int) = (255 shl 24) or (red shl 16) or (green shl 8) or blue
