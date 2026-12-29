package com.acuityframe.app.burst

import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ShortBuffer
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class BurstMergerTest {
    private class Pose(val dx: Double, val dy: Double, val angle: Double)

    private class Wave(val fx: Double, val fy: Double, val phase: Double, val strength: Double)

    private val random = Random(4)
    private val format = RawFormat(WIDTH, HEIGHT, intArrayOf(0, 1, 1, 2), FloatArray(4) { 64f }, 1023f, NOISE, NOISE / 100)
    private val poses = List(8) {
        Pose(random.nextGaussian() * 6, random.nextGaussian() * 6, random.nextGaussian() * 0.002)
    }

    /** Contrast falls with frequency, as in natural scenes, up to about half the pixel sampling limit. */
    private var waves = List(40) {
        val frequency = 0.03 * 50.0.pow(random.nextDouble())
        val direction = random.nextDouble() * PI
        Wave(frequency * cos(direction), frequency * sin(direction), random.nextDouble() * 2 * PI, 0.04 / (1 + frequency))
    }

    private fun scene(pose: Pose, column: Double, row: Double, color: Int): Double {
        val cx = column - WIDTH / 2.0
        val cy = row - HEIGHT / 2.0
        val x = cos(pose.angle) * cx - sin(pose.angle) * cy + pose.dx
        val y = sin(pose.angle) * cx + cos(pose.angle) * cy + pose.dy
        return LEVELS[color] * (1 + waves.sumOf { it.strength * sin(it.fx * x + it.fy * y + it.phase) })
    }

    private fun shot(pose: Pose, square: Int? = null): RawFrame {
        val pixels = ShortArray(WIDTH * HEIGHT) { i ->
            val x = i % WIDTH
            val y = i / WIDTH
            val light = if (inSquare(square, x, y)) 0.9 else scene(pose, x.toDouble(), y.toDouble(), format.colors[y % 2 * 2 + x % 2])
            val noisy = light + random.nextGaussian() * sqrt(NOISE * light + NOISE / 100)
            (64 + noisy * 959).roundToInt().coerceIn(0, 1023).toShort()
        }
        return RawFrame(ShortBuffer.wrap(pixels), WIDTH)
    }

    private fun inSquare(left: Int?, x: Int, y: Int) = left != null && x in left until left + 60 && y in 150 until 210

    /** Merges in strips, as the app does, and returns the RMS error away from the borders. */
    private fun error(frames: List<RawFrame>, poses: List<Pose>, squares: List<Int>? = null): Double {
        val merger = BurstMerger(format, frames)
        val pose = poses[merger.referenceIndex]
        val square = squares?.get(merger.referenceIndex)
        var sum = 0.0
        var count = 0
        for (top in 0 until HEIGHT step 48) {
            val bottom = minOf(top + 48, HEIGHT)
            val rows = FloatArray((bottom - top) * WIDTH * 3)
            merger.mergeRows(top, bottom, rows)
            for (y in maxOf(top, 24) until minOf(bottom, HEIGHT - 24)) for (x in 24 until WIDTH - 24) for (color in 0..2) {
                val expected = if (inSquare(square, x, y)) 0.9 else scene(pose, x.toDouble(), y.toDouble(), color)
                val difference = rows[((y - top) * WIDTH + x) * 3 + color] - expected
                sum += difference * difference
                count++
            }
        }
        return sqrt(sum / count)
    }

    @Test
    fun handheldBurstRecoversDetailThatOneFrameMisses() {
        val frames = poses.map { shot(it) }
        val single = error(frames.take(1), poses)
        val merged = error(frames, poses)
        assertTrue("single $single, merged $merged", merged < single * 0.6)
    }

    @Test
    fun finerGridShowsDetailBetweenTheSensorPixels() {
        // Too fine for one frame's red and blue pixels, like the strokes of small print.
        waves = waves + Wave(1.6, 1.5, 0.0, 0.2)
        val frames = poses.map { shot(it) }
        val coarse = BurstMerger(format, frames)
        val fine = BurstMerger(format, frames, scale = 2)
        val pose = poses[fine.referenceIndex]
        val coarseRows = FloatArray(WIDTH * 41 * 3).also { coarse.mergeRows(200, 241, it) }
        val fineRows = FloatArray(fine.width * 80 * 3).also { fine.mergeRows(400, 480, it) }
        var enlargedError = 0.0
        var fineError = 0.0
        for (y in 1 until 79) for (x in 48 until fine.width - 48) for (color in 0..2) {
            val column = (x + 0.5) / 2 - 0.5
            val row = (y + 0.5) / 2 - 0.5
            val expected = scene(pose, column, 200 + row, color)
            fun near(i: Int, j: Int) = coarseRows[((row.toInt() + j) * WIDTH + column.toInt() + i) * 3 + color].toDouble()
            val fx = column % 1
            val fy = row % 1
            val enlarged = (near(0, 0) * (1 - fx) + near(1, 0) * fx) * (1 - fy) + (near(0, 1) * (1 - fx) + near(1, 1) * fx) * fy
            enlargedError += (enlarged - expected).pow(2)
            fineError += (fineRows[(y * fine.width + x) * 3 + color] - expected).pow(2)
        }
        assertTrue("fine $fineError, enlarged $enlargedError", fineError < 0.7 * enlargedError)
    }

    @Test
    fun croppingKeepsTheColorFilterAndTheMiddle() {
        for (size in listOf(3072, 4096)) for (share in listOf(1f, 0.531f, 0.26f)) {
            val part = middle(size, share)
            assertTrue("$part of $size", part.first % 2 == 0 && part.count() % 4 == 0 && part.first >= 0 && part.last < size)
            assertTrue("$part of $size", abs(part.first + part.last + 1 - size) <= 4 && abs(part.count() - size * share) <= 4)
        }
    }

    @Test
    fun movingObjectDoesNotLeaveAGhost() {
        val squares = List(8) { 150 + 25 * it }
        val frames = poses.mapIndexed { i, pose -> shot(pose, squares[i]) }
        val single = error(frames.take(1), poses, squares)
        val merged = error(frames, poses, squares)
        assertTrue("single $single, merged $merged", merged < single)
    }

    private companion object {
        const val WIDTH = 640
        const val HEIGHT = 480
        const val NOISE = 4e-4f
        val LEVELS = doubleArrayOf(0.25, 0.4, 0.3)
    }
}
