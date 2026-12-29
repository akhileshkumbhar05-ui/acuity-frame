package com.acuityframe.app.camera

import com.acuityframe.app.burst.Plane
import com.acuityframe.app.burst.align
import com.acuityframe.app.detail.PhotoPoint
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max

/**
 * Cancels hand shake by moving the picture back as far as it slipped, within a spare border.
 * How long to hold on has later costs: holding uses up the border, and letting go shows the shake.
 * What it shows changes speed gently, so following a deliberate move does not start with a jump.
 * [choose] picks one of [HOLDS] for each situation. The default was learned in SteadierTest.
 */
internal class Steadier(private val choose: (situation: Int) -> Int = LEARNED::get) {
    /** How far the picture is moved, as a share of the border on each side. */
    var x = 0f
        private set
    var y = 0f
        private set
    private var speedX = 0f
    private var speedY = 0f
    private var shownX = 0f
    private var shownY = 0f

    /** Takes how far the picture slipped in the last [seconds], as a share of the border. */
    fun move(slipX: Float, slipY: Float, seconds: Float) {
        val blend = 1 - exp(-seconds / 0.15f)
        speedX += (slipX / seconds - speedX) * blend
        speedY += (slipY / seconds - speedY) * blend
        val speed = hypot(speedX, speedY)
        val used = max(abs(x), abs(y))
        val moving = if (speed < 1.5f) 0 else if (speed < 5) 1 else 2
        val room = if (used < 0.4f) 0 else if (used < 0.8f) 1 else 2
        val choice = choose(moving * 3 + room)
        val ease = 1 - exp(-seconds / 0.2f)
        shownX += (FOLLOWS[choice] * speedX + x / HOLDS[choice] - shownX) * ease
        shownY += (FOLLOWS[choice] * speedY + y / HOLDS[choice] - shownY) * ease
        val nextX = (x + slipX - shownX * seconds).coerceIn(-1f, 1f)
        val nextY = (y + slipY - shownY * seconds).coerceIn(-1f, 1f)
        // At the end of the border the picture moves with the hand, and goes on from that speed.
        if (abs(nextX) == 1f) shownX = (x + slipX - nextX) / seconds
        if (abs(nextY) == 1f) shownY = (y + slipY - nextY) / seconds
        x = nextX
        y = nextY
    }

    companion object {
        /** Seconds until most of the correction has been let go. */
        val HOLDS = floatArrayOf(0.5f, 1f, 3f)

        /** For each of those, how much of a steady move the picture follows at once. */
        private val FOLLOWS = floatArrayOf(0.9f, 0.4f, 0f)

        /** For each of three speeds, the choice with plenty, some and hardly any border left. */
        val LEARNED = intArrayOf(2, 2, 1, 2, 2, 0, 2, 0, 0)
    }
}

/** Counts frames that went missing between the camera and the screen, and those that followed a slow one. */
internal class Pace {
    @Volatile var frames = 0
        private set
    @Volatile var skipped = 0
        private set
    @Volatile var afterSlow = 0
        private set
    private var lastTime = 0L
    private var lastGap = 0L
    private var lastWork = 0L

    /** Takes when a frame was captured and how long it took to draw, in nanoseconds. */
    fun add(time: Long, work: Long) {
        val gap = time - lastTime
        if (frames > 1 && gap > lastGap * 3 / 2) {
            skipped++
            if (lastWork > lastGap * 9 / 10) afterSlow++
        }
        frames++
        lastTime = time
        lastGap = gap
        lastWork = work
    }
}

/** Measures how far a small picture slips from one frame to the next. */
internal class SlipMeter {
    private var last: List<Plane>? = null

    fun forget() {
        last = null
    }

    /** Returns the slip around [anchor] as a share of the picture's width and height, or none when it is unclear. */
    fun measure(frame: Plane, anchor: PhotoPoint): Pair<Float, Float> {
        val now = listOf(frame, frame.half())
        val before = last
        last = now
        if (before == null || before[0].width != frame.width || before[0].height != frame.height) return 0f to 0f
        val flow = align(before, now, NOISE)
        val x = flow.sample(flow.u, anchor.x, anchor.y)
        val y = flow.sample(flow.v, anchor.x, anchor.y)
        // In the dark or on plain walls, noise can look like movement. A real slip explains most of the difference.
        val clear = hypot(x, y) < 0.5f ||
            difference(before[0], frame, anchor, x, y) < 0.8f * difference(before[0], frame, anchor, 0f, 0f)
        return if (clear) x / frame.width to y / frame.height else 0f to 0f
    }

    private fun difference(before: Plane, now: Plane, anchor: PhotoPoint, x: Float, y: Float): Float {
        var sum = 0f
        for (row in around(anchor.y, now.height)) for (column in around(anchor.x, now.width)) {
            sum += abs(before.at(column, row) - now.at(column + x, row + y))
        }
        return sum
    }

    private fun around(center: Float, size: Int): IntRange {
        val middle = (center * size).toInt()
        return maxOf(0, middle - size / 4)..minOf(size - 1, middle + size / 4)
    }

    private companion object {
        /** About two of 255 steps, squared. */
        const val NOISE = 6e-5f
    }
}
