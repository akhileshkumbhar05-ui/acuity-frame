package com.acuityframe.app.burst

import java.nio.ShortBuffer
import java.util.stream.IntStream
import kotlin.math.exp
import kotlin.math.floor

/** How many seconds each step of the last merged photo took, for Camera check. */
@Volatile internal var lastMergeSteps: String? = null

/** A [share] of [size] sensor pixels around [center], starting on an even one so the color filter lines up. */
internal fun middle(size: Int, share: Float, center: Float = 0.5f): IntRange {
    val length = (size * share).toInt() / 4 * 4
    val start = ((size * center).toInt() - length / 2).coerceIn(0, size - length) / 2 * 2
    return start until start + length
}

/** Burst frames are this many times darker than the phone would take them, so white things keep their detail. */
internal const val HEADROOM = 3f

/** Sensor sensitivity and exposure time for a burst frame. Lowering the sensitivity first costs no light. */
internal fun burstExposure(sensitivity: Int, nanos: Long, lowestSensitivity: Int): Pair<Int, Long> {
    val lowered = (sensitivity / HEADROOM).toInt().coerceAtLeast(minOf(lowestSensitivity, sensitivity))
    return lowered to (nanos * (sensitivity / HEADROOM) / lowered).toLong()
}

/** One RAW16 frame. [stride] counts pixels, not bytes. */
internal class RawFrame(private val pixels: ShortBuffer, private val stride: Int) {
    fun readRow(y: Int, target: ShortArray, offset: Int, width: Int) {
        pixels.duplicate().apply { position(y * stride) }.get(target, offset, width)
    }
}

/**
 * [colors] gives 0, 1 or 2 (red, green, blue) for each position in the repeating 2 x 2 filter.
 * Noise variance at normalized level x is [noiseScale] * x + [noiseOffset].
 */
internal class RawFormat(
    val width: Int,
    val height: Int,
    val colors: IntArray,
    val black: FloatArray,
    val white: Float,
    val noiseScale: Float,
    val noiseOffset: Float,
) {
    init {
        require(width % 2 == 0 && height % 2 == 0)
        require(colors.size == 4 && black.size == 4 && setOf(0, 1, 2) == colors.toSet())
    }

    fun noiseVariance(level: Float): Float = noiseScale * level.coerceAtLeast(0f) + noiseOffset
}

/**
 * Merges a handheld RAW burst into full color at every pixel, a simplified form of
 * Wronski et al., "Handheld Multi-Frame Super-Resolution" (arXiv 1905.03277). Hand shake places
 * real red, green and blue samples between the reference's own, so no color has to be guessed.
 * The merged picture has [scale] pixels for each sensor pixel along each side.
 */
internal class BurstMerger(private val format: RawFormat, private val frames: List<RawFrame>, private val scale: Int = 1) {
    private val rawWidth = format.width
    private val rawHeight = format.height
    val width = rawWidth * scale
    val height = rawHeight * scale
    private val halfWidth = rawWidth / 2
    private val halfHeight = rawHeight / 2
    private val kernel = if (scale == 1) KERNEL else FINE_KERNEL
    val referenceIndex: Int

    /** About how many samples each merged green value averages, on the cautious side. A finer grid shares them out. */
    val samples = frames.size * if (scale == 1) 1f else 0.36f
    private val flows: List<Flow?>
    private val smoothed: List<ShortArray>

    /** Reference luminance at half resolution. */
    val reference: Plane

    init {
        require(frames.isNotEmpty())
        // The sharpest frame has the least motion blur.
        referenceIndex = frames.indices.maxBy { sharpness(luminance(frames[it])) }
        val pyramid = luminance(frames[referenceIndex]).pyramid()
        reference = pyramid.first()
        val noise = format.noiseVariance(reference.data.average().toFloat()) / 4
        val smooth = ArrayList<ShortArray>()
        flows = frames.mapIndexed { index, frame ->
            val plane = if (index == referenceIndex) reference else luminance(frame)
            smooth.add(smooth(plane))
            if (index == referenceIndex) null else align(pyramid, plane.pyramid(), noise)
        }
        smoothed = smooth
    }

    /** Writes linear, black-subtracted sensor RGB for rows [top] until [bottom]. Safe to call in parallel. */
    fun mergeRows(top: Int, bottom: Int, rgb: FloatArray) {
        val rows = CHUNK * scale
        for (start in top until bottom step rows) mergeChunk(top, start, minOf(start + rows, bottom), rgb)
    }

    private fun mergeChunk(top: Int, start: Int, end: Int, rgb: FloatArray) {
        // The correction below compares each row with rows on both sides.
        val first = maxOf(0, start - scale)
        val last = minOf(height, end + scale)
        val average = FloatArray((last - first) * width * 3)
        val awayX = FloatArray(average.size)
        val awayY = FloatArray(average.size)
        averageRows(first, last, average, awayX, awayY)
        val across = scale * 3
        val down = across * width
        for (y in start until end) for (x in 0 until width) for (color in 0..2) {
            val i = ((y - first) * width + x) * 3 + color
            var value = average[i]
            // Samples of a color often lie to one side of a pixel, and the side alternates. Edges look jagged without this.
            if (x in scale until width - scale) value -= awayX[i] * (average[i + across] - average[i - across]) / 2
            if (y in scale until height - scale) value -= awayY[i] * (average[i + down] - average[i - down]) / 2
            rgb[((y - top) * width + x) * 3 + color] = value
        }
    }

    /** Averages the samples around each pixel. [awayX] and [awayY] tell how many sensor pixels away from it they were. */
    private fun averageRows(top: Int, bottom: Int, rgb: FloatArray, awayX: FloatArray, awayY: FloatArray) {
        val weights = FloatArray(rgb.size)
        val halfTop = top / (2 * scale)
        val halfRows = (bottom - 1) / (2 * scale) - halfTop + 1
        val shiftX = FloatArray(halfRows * halfWidth)
        val shiftY = FloatArray(halfRows * halfWidth)
        val trust = FloatArray(halfRows * halfWidth)
        // One extra row on each side lets the minimum in measureTrust agree between neighboring strips.
        val variances = FloatArray((halfRows + 2) * halfWidth) { i ->
            val x = i % halfWidth
            val y = (halfTop + i / halfWidth - 1).coerceIn(0, halfHeight - 1)
            val own = smoothed[referenceIndex][y * halfWidth + x] / LEVELS
            maxOf(localVariance(x, y), format.noiseVariance(own) / 4) + 1e-9f
        }
        for (index in frames.indices) {
            val flow = flows[index]
            if (flow == null) {
                shiftX.fill(0f)
                shiftY.fill(0f)
                trust.fill(1f)
            } else {
                measureTrust(flow, smoothed[index], variances, halfTop, halfRows, shiftX, shiftY, trust)
            }
            accumulate(frames[index], top, bottom, halfTop, shiftX, shiftY, trust, rgb, weights, awayX, awayY)
        }
        val black = FloatArray(3) { color ->
            format.colors.indices.filter { format.colors[it] == color }.map { format.black[it] }.average().toFloat()
        }
        for (i in weights.indices) {
            val level = black[i % 3]
            rgb[i] = (rgb[i] / weights[i] - level) / (format.white - level)
            awayX[i] /= weights[i]
            awayY[i] /= weights[i]
        }
    }

    private fun accumulate(
        frame: RawFrame, top: Int, bottom: Int, halfTop: Int,
        shiftX: FloatArray, shiftY: FloatArray, trust: FloatArray,
        sums: FloatArray, weights: FloatArray, awayX: FloatArray, awayY: FloatArray,
    ) {
        val firstRow = (floor(onSensor(top) + shiftY.min()).toInt() - 1).coerceIn(0, rawHeight - 1)
        val lastRow = (floor(onSensor(bottom) + shiftY.max()).toInt() + 2).coerceIn(firstRow, rawHeight - 1)
        val raw = ShortArray((lastRow - firstRow + 1) * rawWidth)
        for (y in firstRow..lastRow) frame.readRow(y, raw, (y - firstRow) * rawWidth, rawWidth)

        val weightAt = kernel
        val colors = format.colors
        for (y in top until bottom) {
            val halfRow = (y / (2 * scale) - halfTop) * halfWidth
            for (x in 0 until width) {
                val half = halfRow + x / (2 * scale)
                val confidence = trust[half]
                if (confidence == 0f) continue
                val sourceX = onSensor(x) + shiftX[half]
                val sourceY = onSensor(y) + shiftY[half]
                val nearX = floor(sourceX + 0.5f).toInt()
                val nearY = floor(sourceY + 0.5f).toInt()
                if (nearX < 0 || nearX >= rawWidth || nearY < firstRow || nearY > lastRow) continue
                val offX = nearX - sourceX
                val offY = nearY - sourceY
                val kernelX = ((offX + 0.5f) * PHASES).toInt() * 3
                val kernelY = ((offY + 0.5f) * PHASES).toInt() * 3
                val left = if (nearX > 0) weightAt[kernelX] else 0f
                val middle = weightAt[kernelX + 1]
                val right = if (nearX < rawWidth - 1) weightAt[kernelX + 2] else 0f
                val above = if (nearY > firstRow) weightAt[kernelY] * confidence else 0f
                val level = weightAt[kernelY + 1] * confidence
                val below = if (nearY < lastRow) weightAt[kernelY + 2] * confidence else 0f

                val here = (nearY - firstRow) * rawWidth + nearX
                // Samples past an edge weigh nothing, so any other may stand in for them.
                val toLeft = if (nearX > 0) 1 else 0
                val toRight = if (nearX < rawWidth - 1) 1 else 0
                val up = if (nearY > firstRow) here - rawWidth else here
                val down = if (nearY < lastRow) here + rawWidth else here

                // Neighbors on opposite sides have the same color, so the nine samples are added in four groups.
                val sides = left + right
                val ends = above + below
                val sidesAwayX = sides * offX + right - left
                val endsAwayY = ends * offY + below - above
                val output = ((y - top) * width + x) * 3
                val ownColors = (nearY and 1) * 2
                val otherColors = 2 - ownColors
                val column = nearX and 1

                var slot = output + colors[ownColors + column]
                var weight = level * middle
                sums[slot] += weight * (raw[here].toInt() and 0xffff)
                weights[slot] += weight
                awayX[slot] += weight * offX
                awayY[slot] += weight * offY

                slot = output + colors[ownColors + 1 - column]
                weight = level * sides
                sums[slot] += level * (left * (raw[here - toLeft].toInt() and 0xffff) + right * (raw[here + toRight].toInt() and 0xffff))
                weights[slot] += weight
                awayX[slot] += level * sidesAwayX
                awayY[slot] += weight * offY

                slot = output + colors[otherColors + column]
                weight = ends * middle
                sums[slot] += middle * (above * (raw[up].toInt() and 0xffff) + below * (raw[down].toInt() and 0xffff))
                weights[slot] += weight
                awayX[slot] += weight * offX
                awayY[slot] += middle * endsAwayY

                slot = output + colors[otherColors + 1 - column]
                sums[slot] += above * (left * (raw[up - toLeft].toInt() and 0xffff) + right * (raw[up + toRight].toInt() and 0xffff)) +
                    below * (left * (raw[down - toLeft].toInt() and 0xffff) + right * (raw[down + toRight].toInt() and 0xffff))
                weights[slot] += ends * sides
                awayX[slot] += ends * sidesAwayX
                awayY[slot] += sides * endsAwayY
            }
        }
    }

    /** Where the middle of a merged pixel falls among the sensor pixels. */
    private fun onSensor(position: Int) = (position + 0.5f) / scale - 0.5f

    /** Rejects parts of a frame that still differ from the reference, such as moving objects. */
    private fun measureTrust(
        flow: Flow, other: ShortArray, variances: FloatArray, halfTop: Int, halfRows: Int,
        shiftX: FloatArray, shiftY: FloatArray, trust: FloatArray,
    ) {
        val own = smoothed[referenceIndex]
        val raw = FloatArray((halfRows + 2) * halfWidth)
        for (row in -1..halfRows) {
            val y = (halfTop + row).coerceIn(0, halfHeight - 1)
            for (x in 0 until halfWidth) {
                val u = flow.sample(flow.u, (x + 0.5f) / halfWidth, (y + 0.5f) / halfHeight)
                val v = flow.sample(flow.v, (x + 0.5f) / halfWidth, (y + 0.5f) / halfHeight)
                if (row in 0 until halfRows) {
                    shiftX[row * halfWidth + x] = 2 * u
                    shiftY[row * halfWidth + x] = 2 * v
                }
                val sourceX = x + u
                val sourceY = y + v
                if (sourceX < 0 || sourceY < 0 || sourceX > halfWidth - 1 || sourceY > halfHeight - 1) continue
                val difference = (own[y * halfWidth + x] - sample(other, sourceX, sourceY)) / LEVELS
                val i = (row + 1) * halfWidth + x
                raw[i] = (2 * exp(-difference * difference / variances[i]) - 0.12f).coerceIn(0f, 1f)
            }
        }
        for (row in 0 until halfRows) {
            for (x in 0 until halfWidth) {
                var least = 1f
                for (near in row..row + 2) {
                    for (column in maxOf(0, x - 1)..minOf(halfWidth - 1, x + 1)) {
                        least = minOf(least, raw[near * halfWidth + column])
                    }
                }
                trust[row * halfWidth + x] = least
            }
        }
    }

    private fun localVariance(x: Int, y: Int): Float {
        var sum = 0f
        var squares = 0f
        for (row in y - 1..y + 1) {
            for (column in x - 1..x + 1) {
                val value = reference.at(column, row)
                sum += value
                squares += value * value
            }
        }
        return (squares - sum * sum / 9) / 9
    }

    private fun sample(data: ShortArray, x: Float, y: Float): Float {
        val left = x.toInt()
        val top = y.toInt()
        val right = minOf(left + 1, halfWidth - 1)
        val bottom = minOf(top + 1, halfHeight - 1)
        val fx = x - left
        val fy = y - top
        return (data[top * halfWidth + left] * (1 - fx) + data[top * halfWidth + right] * fx) * (1 - fy) +
            (data[bottom * halfWidth + left] * (1 - fx) + data[bottom * halfWidth + right] * fx) * fy
    }

    private fun luminance(frame: RawFrame): Plane {
        val data = FloatArray(halfWidth * halfHeight)
        val black = format.black.sum()
        val range = 4 * format.white - black
        IntStream.range(0, halfHeight).parallel().forEach { y ->
            val rows = ShortArray(2 * rawWidth)
            frame.readRow(2 * y, rows, 0, rawWidth)
            frame.readRow(2 * y + 1, rows, rawWidth, rawWidth)
            for (x in 0 until halfWidth) {
                val sum = (rows[2 * x].toInt() and 0xffff) + (rows[2 * x + 1].toInt() and 0xffff) +
                    (rows[rawWidth + 2 * x].toInt() and 0xffff) + (rows[rawWidth + 2 * x + 1].toInt() and 0xffff)
                data[y * halfWidth + x] = (sum - black) / range
            }
        }
        return Plane(halfWidth, halfHeight, data)
    }

    private fun sharpness(plane: Plane): Double = IntStream.range(0, plane.height).parallel().mapToDouble { y ->
        var sum = 0.0
        for (x in 0 until plane.width - 2) {
            val step = plane.data[y * plane.width + x + 2] - plane.data[y * plane.width + x]
            sum += step * step
        }
        sum
    }.sum()

    /** Stores 3 x 3 means as shorts because every frame's copy stays in memory for the merge. */
    private fun smooth(plane: Plane): ShortArray {
        val result = ShortArray(plane.data.size)
        IntStream.range(0, plane.height).parallel().forEach { y ->
            for (x in 0 until plane.width) {
                var sum = 0f
                for (row in y - 1..y + 1) for (column in x - 1..x + 1) sum += plane.at(column, row)
                result[y * plane.width + x] = (sum / 9 * LEVELS).toInt().toShort()
            }
        }
        return result
    }

    private companion object {
        const val LEVELS = 32000f
        const val PHASES = 32

        /** Sensor rows merged at once, to need little memory. */
        const val CHUNK = 32
        val KERNEL = kernel(0.5f)

        // A finer grid is only worth having if each pixel listens to the samples closest to it.
        val FINE_KERNEL = kernel(0.3f)

        fun kernel(sigma: Float) = FloatArray((PHASES + 1) * 3) {
            val distance = it / 3 / PHASES.toFloat() - 0.5f + it % 3 - 1
            exp(-distance * distance / (2 * sigma * sigma))
        }
    }
}
