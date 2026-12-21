package com.acuityframe.app.camera

import kotlin.math.abs

/** Packed 8-bit Y, U and V values, with luminance in the low byte. */
internal object SceneColor {
    fun pack(y: Int, u: Int, v: Int): Int = y or (u shl 8) or (v shl 16)

    fun luma(color: Int): Int = color and 0xff

    fun difference(first: Int, second: Int, lumaShift: Int = 0): Int {
        val y = abs(luma(first) - luma(second) - lumaShift)
        val u = abs((first ushr 8 and 0xff) - (second ushr 8 and 0xff))
        val v = abs((first ushr 16 and 0xff) - (second ushr 16 and 0xff))
        return y + maxOf(u, v) / 2
    }
}
