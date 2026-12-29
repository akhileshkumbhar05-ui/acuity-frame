package com.acuityframe.app.detail

internal data class PhotoPoint(val x: Float, val y: Float)
internal data class PixelCrop(val left: Int, val top: Int, val right: Int, val bottom: Int)

internal enum class PhotoOrientation(val exif: Int, val rotation: Float, val mirrored: Boolean = false) {
    NORMAL(1, 0f),
    FLIP_HORIZONTAL(2, 0f, true),
    ROTATE_180(3, 180f),
    FLIP_VERTICAL(4, 180f, true),
    TRANSPOSE(5, 90f, true),
    ROTATE_90(6, 90f),
    TRANSVERSE(7, 270f, true),
    ROTATE_270(8, 270f);

    val swapsAxes get() = rotation == 90f || rotation == 270f

    /** Its [rawPoint] leads back from the raw picture. Mirrored turns undo themselves. */
    val inverse get() = when (this) {
        ROTATE_90 -> ROTATE_270
        ROTATE_270 -> ROTATE_90
        else -> this
    }

    fun rawPoint(point: PhotoPoint): PhotoPoint {
        val x = if (mirrored) 1f - point.x else point.x
        return when (rotation) {
            90f -> PhotoPoint(point.y, 1f - x)
            180f -> PhotoPoint(1f - x, 1f - point.y)
            270f -> PhotoPoint(1f - point.y, x)
            else -> PhotoPoint(x, point.y)
        }
    }
}

internal fun detailCrop(width: Int, height: Int, orientation: PhotoOrientation, point: PhotoPoint): PixelCrop {
    val raw = orientation.rawPoint(point)
    val cropWidth = minOf(width, if (orientation.swapsAxes) 240 else 480)
    val cropHeight = minOf(height, if (orientation.swapsAxes) 480 else 240)
    val left = ((raw.x * width).toInt() - cropWidth / 2).coerceIn(0, width - cropWidth)
    val top = ((raw.y * height).toInt() - cropHeight / 2).coerceIn(0, height - cropHeight)
    return PixelCrop(left, top, left + cropWidth, top + cropHeight)
}
