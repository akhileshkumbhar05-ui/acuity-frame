package com.acuityframe.app.burst

import java.util.stream.IntStream
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Finds how much stronger fine contrast is in each part of [wanted] than in [seen], two copies of one photo
 * at about half its size. Only strengths are compared, so small shifts between the copies do no harm.
 */
internal class LocalContrast(seen: IntArray, wanted: IntArray, width: Int, height: Int) {
    private val surroundings = surroundings(seen, width, height)
    private val gains: Plane

    init {
        val own = strength(seen, surroundings, width, height)
        val target = strength(wanted, surroundings(wanted, width, height), width, height)
        gains = Plane(own.width, own.height, FloatArray(own.data.size) { i ->
            fun nearby(plane: Plane) = (-1..1).sumOf { dy ->
                (-1..1).sumOf { dx -> plane.at(i % own.width + dx, i / own.width + dy).toDouble() }
            } / 9
            // Never below 1, because the burst often holds real detail that the other photo smeared.
            sqrt((nearby(target) + FAINT) / (nearby(own) + FAINT)).toFloat().coerceIn(1f, 3f)
        })
    }

    /** Strengthens whole rows of a photo of size [fullWidth] x [fullHeight], starting at row [top]. */
    fun apply(pixels: IntArray, top: Int, fullWidth: Int, fullHeight: Int) {
        for (i in pixels.indices) {
            val x = (i % fullWidth + 0.5f) / fullWidth
            val y = (top + i / fullWidth + 0.5f) / fullHeight
            val gain = gains.at(x * gains.width - 0.5f, y * gains.height - 0.5f)
            val detail = brightness(pixels[i]) - surroundings.at(x * surroundings.width - 0.5f, y * surroundings.height - 0.5f)
            // All colors move together, or faint tints around print would grow too.
            val change = ((gain - 1) * detail * 255).roundToInt()
            var pixel = 255 shl 24
            for (c in 0..2) pixel = pixel or ((channel(pixels[i], c) + change).coerceIn(0, 255) shl (16 - 8 * c))
            pixels[i] = pixel
        }
    }

    private fun surroundings(pixels: IntArray, width: Int, height: Int): Plane {
        val small = shrink(width, height, width / 4, height / 4) { top, count -> pixels.copyOfRange(top * width, (top + count) * width) }
        return Plane(width / 4, height / 4, FloatArray(small.size) { brightness(small[it]) })
    }

    /** Mean squared difference from the surroundings in each tile. */
    private fun strength(pixels: IntArray, around: Plane, width: Int, height: Int): Plane {
        val columns = maxOf(1, width / TILE)
        val rows = maxOf(1, height / TILE)
        val result = FloatArray(columns * rows)
        IntStream.range(0, result.size).parallel().forEach { tile ->
            val left = tile % columns * width / columns
            val right = (tile % columns + 1) * width / columns
            val top = tile / columns * height / rows
            val bottom = (tile / columns + 1) * height / rows
            var sum = 0f
            for (y in top until bottom) for (x in left until right) {
                val detail = brightness(pixels[y * width + x]) -
                    around.at((x + 0.5f) * around.width / width - 0.5f, (y + 0.5f) * around.height / height - 0.5f)
                sum += detail * detail
            }
            result[tile] = sum / ((right - left) * (bottom - top))
        }
        return Plane(columns, rows, result)
    }
}

private const val TILE = 32

/** Two of 255 steps, squared. Weaker contrast is left alone. */
private const val FAINT = 4.0 / (255 * 255)
