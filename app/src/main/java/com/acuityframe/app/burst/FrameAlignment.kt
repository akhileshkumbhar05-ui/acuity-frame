package com.acuityframe.app.burst

import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.floor

/** A luminance image at half RAW resolution or below, normalized to the sensor's range. */
internal class Plane(val width: Int, val height: Int, val data: FloatArray) {
    fun at(x: Int, y: Int): Float = data[y.coerceIn(0, height - 1) * width + x.coerceIn(0, width - 1)]

    fun at(x: Float, y: Float): Float {
        val left = floor(x).toInt()
        val top = floor(y).toInt()
        val fx = x - left
        val fy = y - top
        return (at(left, top) * (1 - fx) + at(left + 1, top) * fx) * (1 - fy) +
            (at(left, top + 1) * (1 - fx) + at(left + 1, top + 1) * fx) * fy
    }

    fun half(): Plane {
        val w = width / 2
        val h = height / 2
        return Plane(w, h, FloatArray(w * h) { i ->
            val x = i % w * 2
            val y = i / w * 2
            (data[y * width + x] + data[y * width + x + 1] +
                data[(y + 1) * width + x] + data[(y + 1) * width + x + 1]) / 4
        })
    }

    fun pyramid(): List<Plane> = generateSequence(this) { if (it.width > 160 && it.height > 80) it.half() else null }.toList()
}

/** Per-tile shifts, in pixels of the plane they were measured on. */
internal class Flow(private val columns: Int, private val rows: Int, val u: FloatArray, val v: FloatArray) {
    /** Interpolates between tile centers at a position given as a fraction of the image. */
    fun sample(field: FloatArray, x: Float, y: Float): Float {
        val column = (x * columns - 0.5f).coerceIn(0f, columns - 1f)
        val row = (y * rows - 0.5f).coerceIn(0f, rows - 1f)
        val left = column.toInt()
        val top = row.toInt()
        val right = minOf(left + 1, columns - 1)
        val bottom = minOf(top + 1, rows - 1)
        val fx = column - left
        val fy = row - top
        return (field[top * columns + left] * (1 - fx) + field[top * columns + right] * fx) * (1 - fy) +
            (field[bottom * columns + left] * (1 - fx) + field[bottom * columns + right] * fx) * fy
    }
}

/**
 * Finds where each part of [reference] sits in [other], coarse to fine. Tiles without enough
 * texture to beat [noiseVariance] keep the shift of the larger area around them.
 */
internal fun align(reference: List<Plane>, other: List<Plane>, noiseVariance: Float): Flow {
    var flow = searchShift(reference.last(), other.last())
    for (level in reference.indices.reversed()) {
        val scale = if (level == reference.lastIndex) 1f else 2f
        // Each halving averages four pixels.
        flow = refine(reference[level], other[level], flow, scale, noiseVariance / (1 shl 2 * level))
    }
    return flow
}

private fun searchShift(reference: Plane, other: Plane): Flow {
    var best = Float.MAX_VALUE
    var bestX = 0
    var bestY = 0
    for (dy in -SEARCH..SEARCH) {
        for (dx in -SEARCH..SEARCH) {
            var error = 0f
            for (y in SEARCH until reference.height - SEARCH) {
                for (x in SEARCH until reference.width - SEARCH) {
                    error += abs(reference.data[y * reference.width + x] - other.data[(y + dy) * other.width + x + dx])
                }
            }
            if (error < best) {
                best = error
                bestX = dx
                bestY = dy
            }
        }
    }
    return Flow(1, 1, floatArrayOf(bestX.toFloat()), floatArrayOf(bestY.toFloat()))
}

private fun refine(reference: Plane, other: Plane, coarse: Flow, scale: Float, noiseVariance: Float): Flow {
    val columns = maxOf(1, reference.width / TILE)
    val rows = maxOf(1, reference.height / TILE)
    val u = FloatArray(columns * rows)
    val v = FloatArray(columns * rows)
    IntStream.range(0, columns * rows).parallel().forEach { tile ->
        val column = tile % columns
        val row = tile / columns
        val centerX = (column + 0.5f) / columns
        val centerY = (row + 0.5f) / rows
        val priorX = coarse.sample(coarse.u, centerX, centerY) * scale
        val priorY = coarse.sample(coarse.v, centerX, centerY) * scale
        val left = column * reference.width / columns
        val right = (column + 1) * reference.width / columns
        val top = row * reference.height / rows
        val bottom = (row + 1) * reference.height / rows
        val stiffness = (right - left) * (bottom - top) * noiseVariance + 1e-9f
        var x = priorX
        var y = priorY
        repeat(ITERATIONS) {
            var xx = stiffness
            var xy = 0f
            var yy = stiffness
            var bx = stiffness * (priorX - x)
            var by = stiffness * (priorY - y)
            for (py in top until bottom) {
                for (px in left until right) {
                    val gx = (reference.at(px + 1, py) - reference.at(px - 1, py)) / 2
                    val gy = (reference.at(px, py + 1) - reference.at(px, py - 1)) / 2
                    val difference = reference.at(px, py) - other.at(px + x, py + y)
                    xx += gx * gx
                    xy += gx * gy
                    yy += gy * gy
                    bx += gx * difference
                    by += gy * difference
                }
            }
            val determinant = xx * yy - xy * xy
            if (determinant > 0) {
                x = (x + (yy * bx - xy * by) / determinant).coerceIn(priorX - MAX_STEP, priorX + MAX_STEP)
                y = (y + (xx * by - xy * bx) / determinant).coerceIn(priorY - MAX_STEP, priorY + MAX_STEP)
            }
        }
        u[tile] = x
        v[tile] = y
    }
    return Flow(columns, rows, u, v)
}

private const val SEARCH = 6
private const val TILE = 64
private const val ITERATIONS = 4
private const val MAX_STEP = 2f
