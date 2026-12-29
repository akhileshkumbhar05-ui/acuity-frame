package com.acuityframe.app.detail

internal data class PhotoPoint(val x: Float, val y: Float)
internal data class PixelCrop(val left: Int, val top: Int, val right: Int, val bottom: Int)

/** A part of a photo. Each side is a share of the photo's width or height. */
internal data class PhotoPart(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    /** Kept in the photo's file, so that the part can be found again. */
    fun note() = "$NOTE$left,$top,$right,$bottom"

    /** Follows both corners through [move]. */
    fun moved(move: (PhotoPoint) -> PhotoPoint): PhotoPart {
        val a = move(PhotoPoint(left, top))
        val b = move(PhotoPoint(right, bottom))
        return PhotoPart(minOf(a.x, b.x), minOf(a.y, b.y), maxOf(a.x, b.x), maxOf(a.y, b.y))
    }

    companion object {
        private const val NOTE = "AcuityFrame detail "

        /** Any other app may have written [note]. */
        fun read(note: String?): PhotoPart? {
            val sides = note?.trim()?.takeIf { it.startsWith(NOTE) }?.removePrefix(NOTE)?.split(",")?.mapNotNull(String::toFloatOrNull)
            if (sides?.size != 4 || sides.any { it !in 0f..1f } || sides[2] - sides[0] < 0.05f || sides[3] - sides[1] < 0.05f) return null
            return PhotoPart(sides[0], sides[1], sides[2], sides[3])
        }
    }
}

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
