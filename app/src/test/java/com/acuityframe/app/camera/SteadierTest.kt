package com.acuityframe.app.camera

import com.acuityframe.app.burst.Plane
import com.acuityframe.app.detail.PhotoPoint
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SteadierTest {
    private val sizes = listOf(0.3, 0.5, 0.8)

    // shortcut: this shake is invented, and only its strength is set from one person's clips. Record more hands before trusting small differences.
    /** How far a picture slips in each frame at 30 a second, in borders: slow wander, sway, tremor and deliberate moves. */
    private fun shake(seed: Int, frames: Int = 1800): List<Pair<Float, Float>> {
        val random = Random(seed)
        fun waves(low: Double, high: Double, strength: Double) = List(4) {
            Triple(random.nextDouble(low, high) * 2 * PI / 30, random.nextDouble(2 * PI), strength * random.nextDouble(0.25, 0.75))
        }
        val hands = List(2) { waves(0.1, 0.5, 0.5) + waves(1.0, 3.0, 0.25) + waves(8.0, 12.0, 0.05) }
        fun hand(axis: Int, t: Int) = sizes[seed % 3] * hands[axis].sumOf { (speed, start, strength) -> strength * sin(speed * t + start) }
        var moving = false
        var left = random.nextInt(100, 250)
        var goalX = 0.0
        var goalY = 0.0
        var moveX = 0.0
        var moveY = 0.0
        return List(frames) { t ->
            if (--left <= 0) {
                moving = !moving
                left = if (moving) random.nextInt(15, 45) else random.nextInt(100, 250)
                val speed = if (moving) random.nextDouble(0.05, 0.22) else 0.0
                val direction = random.nextDouble(2 * PI)
                goalX = speed * cos(direction)
                goalY = speed * sin(direction)
            }
            moveX += (goalX - moveX) / 4
            moveY += (goalY - moveY) / 4
            (moveX + hand(0, t + 1) - hand(0, t)).toFloat() to (moveY + hand(1, t + 1) - hand(1, t)).toFloat()
        }
    }

    /** Average cost of each frame. Even movement looks calm, and sudden changes look like shake. */
    private fun cost(slips: List<Pair<Float, Float>>, steadier: Steadier, afterFrame: (Float) -> Unit = {}): Double {
        var lastX = 0f
        var lastY = 0f
        return slips.map { (slipX, slipY) ->
            val x = steadier.x
            val y = steadier.y
            steadier.move(slipX, slipY, 1 / 30f)
            val shownX = slipX - (steadier.x - x)
            val shownY = slipY - (steadier.y - y)
            val cost = (hypot(shownX - lastX, shownY - lastY) + 0.1f * hypot(shownX, shownY)).coerceAtMost(0.27f)
            lastX = shownX
            lastY = shownY
            afterFrame(cost)
            cost
        }.average()
    }

    /** Q-learning (Watkins and Dayan, 1992). Each choice is kept for a while, because one frame hardly shows its effect. */
    private fun learn(seed: Int): IntArray {
        val random = Random(seed)
        val holds = Steadier.HOLDS.size
        val worth = Array(9) { FloatArray(holds) }
        repeat(EPISODES) { episode ->
            val rate = 0.2f / (1 + episode / 60f)
            var situation = -1
            var choice = 0
            var paid = 0f
            var frames = 0
            cost(shake(10_000 * seed + episode), Steadier { next ->
                if (situation < 0 || frames == KEEP) {
                    if (situation >= 0) {
                        val slot = worth[situation]
                        slot[choice] += rate * (-paid + 0.8f * worth[next].max() - slot[choice])
                    }
                    situation = next
                    choice = if (random.nextFloat() < 0.2f) random.nextInt(holds) else worth[next].indices.maxBy { worth[next][it] }
                    paid = 0f
                    frames = 0
                }
                choice
            }) { paid += it; frames++ }
        }
        return IntArray(9) { situation -> worth[situation].indices.maxBy { worth[situation][it] } }
    }

    private fun average(shakes: List<List<Pair<Float, Float>>>, choose: (Int) -> Int) = shakes.map { cost(it, Steadier(choose)) }.average()

    @Test
    fun theAppUsesTheBestOfSeveralTrainings() {
        val rehearsals = List(12) { shake(2000 + it) }
        val best = (1..4).map(::learn).minBy { average(rehearsals, it::get) }
        assertArrayEquals(best, Steadier.LEARNED)
    }

    @Test
    fun learnedChoicesBeatHoldingTheSameWayAllTheTime() {
        val unseen = List(24) { shake(1000 + it) }
        val learned = average(unseen, Steadier.LEARNED::get)
        val same = Steadier.HOLDS.indices.minOf { hold -> average(unseen) { hold } }
        assertTrue("learned $learned, best single hold $same", learned < 0.95 * same)
    }

    /** A textured picture that slipped by ([x], [y]) pixels, with sensor noise. */
    private fun frame(x: Float, y: Float, seed: Int, contrast: Float = 0.3f) = Random(seed).let { random ->
        Plane(160, 352, FloatArray(160 * 352) { i ->
            val px = i % 160 - x
            val py = i / 160 - y
            0.5f + contrast * (sin(px / 5) * cos(py / 7) + sin((px + py) / 11)) / 2 + 0.01f * (random.nextFloat() - 0.5f)
        })
    }

    @Test
    fun measuresSmallAndLargeSlips() {
        val meter = SlipMeter()
        meter.measure(frame(0f, 0f, 1), CENTER)
        for ((x, y) in listOf(0.3f to -0.4f, 5.6f to 3.2f, -9f to 8f)) {
            meter.forget()
            meter.measure(frame(0f, 0f, 1), CENTER)
            val (slipX, slipY) = meter.measure(frame(x, y, 2), CENTER)
            assertTrue("$x, $y: ${slipX * 160}, ${slipY * 352}", hypot(slipX * 160 - x, slipY * 352 - y) < 0.25f)
        }
    }

    @Test
    fun noiseOnAPlainWallIsNotMovement() {
        val meter = SlipMeter()
        repeat(6) { seed ->
            val (x, y) = meter.measure(frame(0f, 0f, seed, contrast = 0f), CENTER)
            assertTrue("$x, $y", hypot(x * 160, y * 352) < 0.5f)
        }
    }

    private companion object {
        const val EPISODES = 400
        const val KEEP = 10
        val CENTER = PhotoPoint(0.5f, 0.5f)
    }

    @Test
    fun countsFramesThatWentMissing() {
        val pace = Pace()
        var time = 0L
        for (i in 0 until 90) {
            // One frame is missing after the 30th, and two after the 60th, which was slow to draw.
            time += if (i == 31) 66 else if (i == 61) 99 else 33
            pace.add(time, if (i == 60) 40 else 10)
        }
        assertEquals(listOf(90, 2, 1), listOf(pace.frames, pace.skipped, pace.afterSlow))
    }
}
