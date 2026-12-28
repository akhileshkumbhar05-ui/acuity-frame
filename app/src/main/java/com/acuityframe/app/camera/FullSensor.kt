package com.acuityframe.app.camera

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val BLOCK = 64
private val WINDOW = DoubleArray(BLOCK) { 0.5 - 0.5 * cos(2 * PI * it / BLOCK) }

/**
 * Strength of the finest detail in the [side] x [side] difference between two frames, relative to detail
 * half as fine. An enlarged photo has almost nothing in the finest band, whatever the scene or motion.
 */
internal fun fineDetail(difference: FloatArray, side: Int): Double {
    val power = DoubleArray(BLOCK / 2)
    fun addLine(start: Int, step: Int) {
        for (block in 0 until side / BLOCK) for (bin in BLOCK / 8 until BLOCK / 2) {
            var real = 0.0
            var imaginary = 0.0
            for (i in 0 until BLOCK) {
                val value = difference[start + (block * BLOCK + i) * step] * WINDOW[i]
                val angle = 2 * PI * ((bin * i) % BLOCK) / BLOCK
                real += value * cos(angle)
                imaginary += value * sin(angle)
            }
            power[bin] += real * real + imaginary * imaginary
        }
    }
    // Every fourth line is plenty for a stable average.
    for (line in 0 until side step 4) {
        addLine(line * side, 1)
        addLine(line, side)
    }
    val coarser = power.slice(BLOCK / 8 until BLOCK / 4).average()
    return if (coarser > 0) power.slice(BLOCK / 4 until BLOCK / 2).average() / coarser else 0.0
}

/** The middle of a square, enlarged twofold back to the original [side]. */
internal fun enlargeCenter(pixels: FloatArray, side: Int): FloatArray {
    val corner = side / 4
    return FloatArray(side * side) { index ->
        val x = index % side
        val y = index / side
        val at = (corner + y / 2) * side + corner + x / 2
        val right = x % 2
        val below = (y % 2) * side
        (pixels[at] + pixels[at + right] + pixels[at + below] + pixels[at + right + below]) / 4
    }
}

/** [readout] is the sensor readout time relative to the normal photo, or null when the phone does not report it. */
internal fun verdict(readout: Double?, detail: Double, enlargedDetail: Double): String {
    val slower = readout != null && readout >= 1.5
    val finer = detail >= 2 * enlargedDetail
    return when {
        slower && finer -> "REAL full-sensor detail"
        !slower && !finer -> "looks like an ENLARGED normal photo"
        else -> "UNCLEAR, compare the saved photos"
    }
}

/** The largest photo size in a [format, width, height, direction] table, if it beats [normalPixels]. */
internal fun largestPhotoSize(table: IntArray, normalPixels: Long): Pair<Int, Int>? =
    table.toList().chunked(4)
        .filter { it.size == 4 && it[0] in PHOTO_FORMATS && it[3] == 0 }
        .map { it[1] to it[2] }
        .maxByOrNull { it.first.toLong() * it.second }
        ?.takeIf { it.first.toLong() * it.second > normalPixels * 3 / 2 }

// The camera layer's own codes for JPEG and YUV, which differ from ImageFormat's.
private val PHOTO_FORMATS = setOf(0x21, 0x23)
