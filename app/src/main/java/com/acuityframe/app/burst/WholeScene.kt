package com.acuityframe.app.burst

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import com.acuityframe.app.detail.PhotoPart
import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot

/** A turn and change of size by ([along], [aside]), then a move by [x] and [y] pixels. */
internal class Placement(val along: Float, val aside: Float, val x: Float, val y: Float) {
    fun mapX(px: Float, py: Float) = along * px - aside * py + x
    fun mapY(px: Float, py: Float) = aside * px + along * py + y
}

/**
 * Puts [detail] back into the phone's photo of the whole [scene], which was taken a moment earlier.
 * [detail] has [scale] pixels for each sensor pixel and covers [columns] and [rows] of a sensor [width] by [height].
 * Changes the edges of [detail]. Returns the photo and where the detail is in it.
 */
internal fun placeInScene(
    detail: Bitmap, scene: Bitmap, width: Int, height: Int, columns: IntRange, rows: IntRange, scale: Int,
): Pair<Bitmap, PhotoPart> {
    val toSensor = Matrix().apply { setScale(width / scene.width.toFloat(), height / scene.height.toFloat()) }
    // Both around the detail, with one pixel for each sensor pixel.
    val around = Bitmap.createBitmap(columns.count(), rows.count(), Bitmap.Config.ARGB_8888)
    Canvas(around).apply {
        translate(-columns.first.toFloat(), -rows.first.toFloat())
        drawBitmap(scene, toSensor, Paint(Paint.FILTER_BITMAP_FLAG))
    }
    val small = Bitmap.createScaledBitmap(detail, around.width, around.height, true)
    val found = findPlacement(brightness(small), brightness(around))
    around.recycle()
    if (small !== detail) small.recycle()

    val back = Matrix().apply {
        setValues(floatArrayOf(found.along, -found.aside, found.x, found.aside, found.along, found.y, 0f, 0f, 1f))
        check(invert(this)) { "The photos do not fit together" }
    }
    val toWhole = Matrix(toSensor).apply {
        postTranslate(-columns.first.toFloat(), -rows.first.toFloat())
        postConcat(back)
        postTranslate(columns.first.toFloat(), rows.first.toFloat())
        postScale(scale.toFloat(), scale.toFloat())
    }
    // Moving the scene uncovers a sliver along some sides, which is cut off.
    val w = scene.width.toFloat()
    val h = scene.height.toFloat()
    val corners = floatArrayOf(0f, 0f, w, 0f, w, h, 0f, h).also(toWhole::mapPoints)
    val left = ceil(maxOf(0f, corners[0], corners[6]))
    val top = ceil(maxOf(0f, corners[1], corners[3]))
    val right = floor(minOf(width * scale.toFloat(), corners[2], corners[4]))
    val bottom = floor(minOf(height * scale.toFloat(), corners[5], corners[7]))
    val whole = Bitmap.createBitmap((right - left).toInt(), (bottom - top).toInt(), Bitmap.Config.ARGB_8888)
    fadeEdges(detail)
    // This is the largest picture of all, so every core draws a part of it.
    IntStream.range(0, BANDS).parallel().forEach { band ->
        Canvas(whole).apply {
            clipRect(0, band * whole.height / BANDS, whole.width, (band + 1) * whole.height / BANDS)
            translate(-left, -top)
            drawPaint(Paint(Paint.FILTER_BITMAP_FLAG).apply {
                shader = BitmapShader(scene, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(toWhole) }
            })
            drawBitmap(detail, columns.first * scale.toFloat(), rows.first * scale.toFloat(), null)
        }
    }
    fun across(column: Int) = ((column * scale - left) / whole.width).coerceIn(0f, 1f)
    fun down(row: Int) = ((row * scale - top) / whole.height).coerceIn(0f, 1f)
    return whole to PhotoPart(across(columns.first), down(rows.first), across(columns.last + 1), down(rows.last + 1))
}

private fun brightness(picture: Bitmap): Plane {
    val pixels = IntArray(picture.width * picture.height)
    picture.getPixels(pixels, 0, picture.width, 0, 0, picture.width, picture.height)
    return Plane(picture.width, picture.height, FloatArray(pixels.size) { i ->
        val pixel = pixels[i]
        ((pixel shr 16 and 255) + 2 * (pixel shr 8 and 255) + (pixel and 255)) / 1020f
    })
}

private fun fadeEdges(picture: Bitmap) {
    picture.setHasAlpha(true)
    val canvas = Canvas(picture)
    val w = picture.width.toFloat()
    val h = picture.height.toFloat()
    val fade = minOf(w, h) / 16
    fun side(left: Float, top: Float, right: Float, bottom: Float, fromX: Float, fromY: Float, toX: Float, toY: Float) =
        canvas.drawRect(left, top, right, bottom, Paint().apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            shader = LinearGradient(fromX, fromY, toX, toY, Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP)
        })
    side(0f, 0f, fade, h, 0f, 0f, fade, 0f)
    side(w - fade, 0f, w, h, w, 0f, w - fade, 0f)
    side(0f, 0f, w, fade, 0f, 0f, 0f, fade)
    side(0f, h - fade, w, h, 0f, h, 0f, h - fade)
}

/** Finds where [detail] lies in [scene], two pictures of one thing that differ by a little hand movement. */
internal fun findPlacement(detail: Plane, scene: Plane): Placement {
    // Smaller copies than for a burst, because more time passes between these two.
    fun copies(plane: Plane) = generateSequence(plane) { if (it.width > 80 && it.height > 80) it.half() else null }.toList()
    val flow = align(copies(detail), copies(scene), NOISE)
    val points = List(COLUMNS * ROWS) { i ->
        val x = (i % COLUMNS + 0.5f) / COLUMNS
        val y = (i / COLUMNS + 0.5f) / ROWS
        val px = x * detail.width
        val py = y * detail.height
        floatArrayOf(px, py, px + flow.sample(flow.u, x, y), py + flow.sample(flow.v, x, y))
    }
    var placement = fit(points)
    // Things that moved, and plain parts that were misjudged, must not pull the rest along.
    repeat(4) {
        val now = placement
        placement = fit(points.sortedBy { hypot(now.mapX(it[0], it[1]) - it[2], now.mapY(it[0], it[1]) - it[3]) }.take(points.size / 2))
    }
    val x = detail.width / 2f
    val y = detail.height / 2f
    val believable = abs(placement.along - 1) < 0.05f && abs(placement.aside) < 0.05f &&
        abs(placement.mapX(x, y) - x) < x / 2 && abs(placement.mapY(x, y) - y) < y / 2
    return if (believable) placement else Placement(1f, 0f, 0f, 0f)
}

/** The least squares placement for points given as x, y and where they went. */
private fun fit(points: List<FloatArray>): Placement {
    val middle = FloatArray(4) { i -> points.map { it[i] }.average().toFloat() }
    var along = 0f
    var aside = 0f
    var size = 0f
    for (point in points) {
        val (x, y, toX, toY) = FloatArray(4) { point[it] - middle[it] }.asList()
        along += x * toX + y * toY
        aside += x * toY - y * toX
        size += x * x + y * y
    }
    along /= size
    aside /= size
    return Placement(
        along, aside, middle[2] - along * middle[0] + aside * middle[1], middle[3] - aside * middle[0] - along * middle[1],
    )
}

/** About three of 255 steps, squared. */
private const val NOISE = 1.4e-4f
private const val COLUMNS = 12
private const val BANDS = 16
private const val ROWS = 12
