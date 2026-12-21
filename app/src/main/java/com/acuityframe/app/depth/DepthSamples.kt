package com.acuityframe.app.depth

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Reads a small patch around the reticle from ARCore's little-endian depth image. */
internal fun medianDepthMillimeters(
    pixels: ByteBuffer,
    width: Int,
    height: Int,
    rowStride: Int,
    pixelStride: Int,
    u: Float,
    v: Float,
): Int? {
    if (u !in 0f..<1f || v !in 0f..<1f || width <= 0 || height <= 0) return null

    val centerX = (u * width).toInt()
    val centerY = (v * height).toInt()
    val samples = IntArray(25)
    var count = 0
    val buffer = pixels.duplicate().order(ByteOrder.LITTLE_ENDIAN)
    val origin = buffer.position()
    for (y in maxOf(0, centerY - 2)..minOf(height - 1, centerY + 2)) {
        for (x in maxOf(0, centerX - 2)..minOf(width - 1, centerX + 2)) {
            val offset = origin + y * rowStride + x * pixelStride
            if (offset + 1 >= buffer.limit()) continue
            val depth = buffer.getShort(offset).toInt() and 0xffff
            if (depth != 0) samples[count++] = depth
        }
    }
    if (count < 5) return null
    samples.sort(0, count)
    return samples[count / 2]
}
