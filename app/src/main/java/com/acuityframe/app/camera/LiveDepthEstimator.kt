package com.acuityframe.app.camera

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class LiveDepthEstimator(context: Context) {
    private data class Estimate(val binding: Any, val capturedAt: Long, val map: DepthFocusMap?)

    private val assets = context.applicationContext.assets
    private val worker = Executors.newSingleThreadExecutor()
    private val pending = AtomicBoolean()
    private val unavailable = AtomicBoolean()
    private val latest = AtomicReference<Estimate?>()
    private val input by lazy { ByteBuffer.allocateDirect(SIDE * SIDE * 3 * 4).order(ByteOrder.nativeOrder()) }
    private val output by lazy { ByteBuffer.allocateDirect(SIDE * SIDE * 4).order(ByteOrder.nativeOrder()) }
    private var interpreter: Interpreter? = null
    private var sampledAt = -INTERVAL_MS

    /** Called on the camera analysis thread. Only the downsample is made while the frame is open. */
    fun offer(frame: CameraFrame, binding: Any) {
        val now = SystemClock.elapsedRealtime()
        if (unavailable.get() || now - sampledAt < INTERVAL_MS || !pending.compareAndSet(false, true)) return
        sampledAt = now
        try {
            var darkest = 255
            var brightest = 0
            input.clear()
            for (row in 0 until SIDE) {
                val sourceY = (2 * row + 1) * frame.height / (2 * SIDE)
                for (column in 0 until SIDE) {
                    val sourceX = (2 * column + 1) * frame.width / (2 * SIDE)
                    val pixel = frame.sample(sourceX, sourceY)
                    val luma = SceneColor.luma(pixel)
                    darkest = minOf(darkest, luma)
                    brightest = maxOf(brightest, luma)
                    val y = (luma - 16).coerceAtLeast(0) * 298
                    val u = (pixel ushr 8 and 0xff) - 128
                    val v = (pixel ushr 16 and 0xff) - 128
                    input.putFloat((channel(y + 409 * v) - 0.485f) / 0.229f)
                    input.putFloat((channel(y - 100 * u - 208 * v) - 0.456f) / 0.224f)
                    input.putFloat((channel(y + 516 * u) - 0.406f) / 0.225f)
                }
            }
            if (brightest - darkest < 16) {
                latest.set(Estimate(binding, now, null))
                pending.set(false)
                return
            }
            worker.execute { infer(binding, now) }
        } catch (error: RuntimeException) {
            pending.set(false)
            throw error
        }
    }

    fun meteringSize(binding: Any, x: Float, y: Float): Float {
        val estimate = latest.get()
        return if (estimate?.binding === binding &&
            SystemClock.elapsedRealtime() - estimate.capturedAt <= MAX_AGE_MS
        ) {
            estimate.map?.meteringSize(x, y) ?: DepthFocusMap.DEFAULT_SIZE
        } else {
            DepthFocusMap.DEFAULT_SIZE
        }
    }

    fun close() {
        worker.execute { interpreter?.close() }
        worker.shutdown()
    }

    private fun infer(binding: Any, now: Long) {
        try {
            // The model's own threads inherit this. Finding depth can wait, but the next frame of a video cannot.
            if (interpreter == null) Process.setThreadPriority(5 * Process.THREAD_PRIORITY_LESS_FAVORABLE)
            val model = interpreter ?: openModel().also { interpreter = it }
            input.rewind()
            output.clear()
            model.run(input, output)
            output.rewind()
            val depth = FloatArray(SIDE * SIDE)
            output.asFloatBuffer().get(depth)
            latest.set(Estimate(binding, now, DepthFocusMap.from(depth, SIDE, SIDE)))
        } catch (error: Exception) {
            unavailable.set(true)
            Log.w(TAG, "Live depth unavailable; using normal tap focus", error)
        } catch (error: LinkageError) {
            unavailable.set(true)
            Log.w(TAG, "Live depth runtime unavailable; using normal tap focus", error)
        } finally {
            pending.set(false)
        }
    }

    private fun openModel(): Interpreter = assets.openFd("midas-v2.1-small.tflite").use { asset ->
        asset.createInputStream().use { input ->
            val model = input.channel.map(FileChannel.MapMode.READ_ONLY, asset.startOffset, asset.length)
            Interpreter(model, Interpreter.Options().setNumThreads(2))
        }
    }

    private fun channel(value: Int): Float = ((value + 128) shr 8).coerceIn(0, 255) / 255f

    private companion object {
        const val SIDE = 256
        const val INTERVAL_MS = 350L
        const val MAX_AGE_MS = 900L
        const val TAG = "AcuityDepth"
    }
}
