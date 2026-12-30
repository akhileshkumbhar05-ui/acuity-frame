package com.acuityframe.app.burst

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.stream.IntStream
import kotlin.math.abs
import org.tensorflow.lite.Interpreter

private const val MODEL = "photo-detail.tflite"

/** Sides of the square the model reads. It returns one twice as large. */
private const val TILE = 224

/** How far the model looks around a pixel. */
private const val AROUND = 10

/** Pixels this far apart that differ by more than 8 of 255 steps in each color may be worth sharpening. */
private const val STEP = 4
private const val PLAIN = 24

/** Sharpens [photo] with a network that learned from a far larger one. It needs a photo on the finer burst grid. */
internal fun bringOutDetail(photo: Bitmap, assets: AssetManager) {
    // That grid is finer than the detail on it, and the model learned on pictures without spare pixels.
    val small = Bitmap.createScaledBitmap(photo, photo.width / 2, photo.height / 2, true)
    val input = ByteBuffer.allocateDirect(TILE * TILE * 3 * 4).order(ByteOrder.nativeOrder())
    val output = ByteBuffer.allocateDirect(4 * TILE * TILE * 3 * 4).order(ByteOrder.nativeOrder())
    // Copying whole tiles to and from those is much faster than one number at a time.
    val before = FloatArray(TILE * TILE * 3)
    val after = FloatArray(4 * before.size)
    val model = assets.openFd(MODEL).use { asset ->
        asset.createInputStream().use { it.channel.map(FileChannel.MapMode.READ_ONLY, asset.startOffset, asset.length) }
    }
    val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
    Interpreter(model, Interpreter.Options().setNumThreads(threads)).use { interpreter ->
        forEachTile(small.width, small.height, TILE, AROUND) { tile ->
            val pixels = IntArray(tile.width * tile.height)
            small.getPixels(pixels, 0, tile.width, tile.left, tile.top, tile.width, tile.height)
            if (isPlain(pixels, tile.width)) {
                // The model adds nothing here, so this is what it would return.
                val part = Rect(tile.keepColumns.first, tile.keepRows.first, tile.keepColumns.last + 1, tile.keepRows.last + 1)
                val twice = Rect(2 * part.left, 2 * part.top, 2 * part.right, 2 * part.bottom)
                Canvas(photo).drawBitmap(small, part, twice, Paint(Paint.FILTER_BITMAP_FLAG))
                return@forEachTile
            }
            for (y in 0 until TILE) for (x in 0 until TILE) {
                // Small photos do not fill a tile, so their edges are repeated.
                val pixel = pixels[minOf(y, tile.height - 1) * tile.width + minOf(x, tile.width - 1)]
                for (c in 0..2) before[(y * TILE + x) * 3 + c] = (pixel shr (16 - 8 * c) and 255) / 255f
            }
            input.clear()
            input.asFloatBuffer().put(before)
            output.clear()
            interpreter.run(input, output)
            output.rewind()
            output.asFloatBuffer().get(after)
            val width = 2 * tile.keepColumns.count()
            val sharp = IntArray(width * 2 * tile.keepRows.count())
            IntStream.range(0, sharp.size / width).parallel().forEach { y ->
                val from = ((2 * (tile.keepRows.first - tile.top) + y) * 2 * TILE + 2 * (tile.keepColumns.first - tile.left)) * 3
                for (x in 0 until width) {
                    var pixel = 255 shl 24
                    for (c in 0..2) pixel = pixel or ((after[from + x * 3 + c] * 255 + 0.5f).toInt().coerceIn(0, 255) shl (16 - 8 * c))
                    sharp[y * width + x] = pixel
                }
            }
            photo.setPixels(sharp, 0, width, 2 * tile.keepColumns.first, 2 * tile.keepRows.first, width, sharp.size / width)
        }
    }
    small.recycle()
}

/** Whether nothing in a picture stands out, like a wall or a switched-off screen, so that there is nothing to sharpen. */
internal fun isPlain(pixels: IntArray, width: Int): Boolean {
    fun differs(a: Int, b: Int) = (0..2).sumOf { abs(channel(a, it) - channel(b, it)) } > PLAIN
    return pixels.indices.none { i ->
        i % width >= STEP && differs(pixels[i], pixels[i - STEP]) || i >= STEP * width && differs(pixels[i], pixels[i - STEP * width])
    }
}

/** A part to read, and the middle of it to keep. */
internal class Tile(
    val left: Int, val top: Int, val width: Int, val height: Int, val keepColumns: IntRange, val keepRows: IntRange,
)

/** Covers a picture with tiles that overlap by [around] on each side, so that their seams do not show. */
internal fun forEachTile(width: Int, height: Int, size: Int, around: Int, action: (Tile) -> Unit) {
    fun parts(length: Int): List<Pair<Int, IntRange>> {
        val step = size - 2 * around
        return (0 until length step step).map { first ->
            val start = (first - around).coerceIn(0, maxOf(0, length - size))
            start to (first until minOf(first + step, length))
        }
    }
    for ((top, rows) in parts(height)) for ((left, columns) in parts(width)) {
        action(Tile(left, top, minOf(size, width - left), minOf(size, height - top), columns, rows))
    }
}
