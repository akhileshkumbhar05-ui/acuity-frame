package com.acuityframe.app.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.HardwareBuffer
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.exifinterface.media.ExifInterface
import com.acuityframe.app.R
import com.acuityframe.app.burst.BurstActivity
import com.acuityframe.app.detail.PhotoOrientation
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Tries to take full-sensor photos the phone does not advertise, and checks whether their detail is real. */
@RequiresApi(29)
class FullSensorActivity : ComponentActivity(), SurfaceHolder.Callback {
    /** Two frames of one still scene: their difference, and the sensor readout time. */
    private class FramePair(val difference: FloatArray, val readoutNanos: Long?)
    private class Opened(val device: CameraDevice, val closed: CompletableFuture<Unit>)

    private lateinit var manager: CameraManager
    private lateinit var surface: SurfaceView
    private lateinit var status: TextView
    private lateinit var start: View
    private lateinit var cameraId: String
    private lateinit var camera: C
    private lateinit var previewSize: Size
    private val thread = HandlerThread("full-sensor-camera").apply { start() }
    private val handler = Handler(thread.looper)

    // Camera work runs here one step at a time and blocks, while callbacks arrive on the handler.
    private val worker = Executors.newSingleThreadExecutor()
    private var task: Future<*>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_burst)
        status = findViewById(R.id.burst_status)
        start = findViewById(R.id.burst_shutter)
        start.isEnabled = false
        surface = findViewById(R.id.burst_preview)
        start.contentDescription = getString(R.string.full_sensor_test)
        surface.contentDescription = getString(R.string.full_sensor_test)
        surface.keepScreenOn = true
        findViewById<View>(R.id.burst_back).setOnClickListener { finish() }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.burst_root)) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }

        manager = getSystemService(CameraManager::class.java)
        cameraId = BurstActivity.burstCamera(this) ?: run {
            status.setText(R.string.camera_unavailable)
            return
        }
        camera = manager.getCameraCharacteristics(cameraId)
        previewSize = checkNotNull(camera[C.SCALER_STREAM_CONFIGURATION_MAP]).getOutputSizes(SurfaceHolder::class.java)
            .filter { it.width * 3 == it.height * 4 && it.width <= 1920 }
            .maxByOrNull { it.width } ?: Size(640, 480)
        start.setOnClickListener {
            start.isEnabled = false
            // Stops the aiming preview, which holds the worker until then.
            task?.cancel(true)
            task = worker.submit(::runTest)
        }
        surface.holder.setFixedSize(previewSize.width, previewSize.height)
        surface.holder.addCallback(this)
        // The preview stream is 4:3 and this screen is locked to portrait.
        (surface.parent as View).addOnLayoutChangeListener { parent, _, _, _, _, _, _, _, _ ->
            val width = minOf(parent.width, parent.height * 3 / 4)
            if (width > 0 && surface.layoutParams.width != width) {
                surface.post {
                    surface.layoutParams = surface.layoutParams.apply {
                        this.width = width
                        height = width * 4 / 3
                    }
                }
            }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (width != previewSize.width || height != previewSize.height || task?.isDone == false) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            status.setText(R.string.camera_permission_needed)
            return
        }
        status.setText(R.string.camera_starting)
        task = worker.submit(::aim)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        start.isEnabled = false
        task?.cancel(true)
    }

    override fun onDestroy() {
        worker.shutdownNow()
        // Lets a cancelled step close its camera before the callbacks stop.
        handler.postDelayed({ thread.quitSafely() }, CLOSE_WAIT_MS * 2)
        super.onDestroy()
    }

    /** Shows a live preview until interrupted. */
    private fun aim() {
        try {
            withCamera { device ->
                val session = openSession(device, listOf(OutputConfiguration(surface.holder.surface)))
                session.setRepeatingRequest(request(device, CameraDevice.TEMPLATE_PREVIEW, null).build(), null, handler)
                runOnUiThread {
                    if (isDestroyed || !surface.holder.surface.isValid) return@runOnUiThread
                    status.setText(R.string.full_sensor_aim)
                    start.isEnabled = true
                }
                Thread.sleep(Long.MAX_VALUE)
            }
        } catch (_: InterruptedException) {
            // The test is starting or the screen is closing.
        } catch (error: Exception) {
            Log.w(TAG, "Could not start preview", error)
            runOnUiThread { status.setText(R.string.camera_unavailable) }
        }
    }

    private fun runTest() {
        val report = StringBuilder("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, camera $cameraId\n")
        fun add(line: String) {
            Log.i(TAG, line)
            report.appendLine(line)
        }
        try {
            val normal = checkNotNull(camera[C.SCALER_STREAM_CONFIGURATION_MAP])
                .getOutputSizes(ImageFormat.JPEG).maxBy { it.width.toLong() * it.height }
            val full = fullSize(normal, ::add)
            val name = "AcuityFrame_${System.currentTimeMillis()}"

            show(getString(R.string.full_sensor_step, 1, 1 + FORMATS.size * 2))
            add("\nNormal photo, ${normal.width} x ${normal.height}")
            val baseline = attempt(normal, ImageFormat.JPEG, null, "${name}_normal.jpg", ::add)
            val enlarged = baseline?.let { fineDetail(enlargeCenter(it.difference, SIDE), SIDE) }
            enlarged?.let { add("  Fine detail if enlarged: ${"%.3f".format(Locale.ROOT, it)}") }

            var step = 2
            for ((label, format) in FORMATS) for (remosaic in listOf(false, true)) {
                show(getString(R.string.full_sensor_step, step++, 1 + FORMATS.size * 2))
                add("\nFull $label, ${full.width} x ${full.height}, Nothing setting ${if (remosaic) "on" else "untouched"}")
                val file = "${name}_full_${label.lowercase(Locale.ROOT)}${if (remosaic) "_on" else ""}.jpg"
                val pair = attempt(full, format, if (remosaic) 1 else null, file, ::add) ?: continue
                if (enlarged == null) continue
                val readout = pair.readoutNanos?.let { nanos -> baseline.readoutNanos?.let { nanos.toDouble() / it } }
                add("  Result: ${verdict(readout, fineDetail(pair.difference, SIDE), enlarged)}")
            }
        } catch (_: InterruptedException) {
            return
        } catch (error: Exception) {
            add("Test stopped: $error")
        }
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            status.setText(R.string.full_sensor_done)
            showReport(R.string.full_sensor_test, report.trim().toString())
            if (surface.holder.surface.isValid) task = worker.submit(::aim)
        }
    }

    /** Asks for the maker's own full-size settings by name, because the phone leaves them out of its list. */
    private fun fullSize(normal: Size, add: (String) -> Unit): Size {
        val pixels = normal.width.toLong() * normal.height
        var found: Size? = null
        for (name in SIZE_TABLES) {
            val table = runCatching { camera[C.Key(name, IntArray::class.java)] }.getOrElse { error ->
                add("$name: not available (${error.message?.take(80)})")
                null
            } ?: continue
            val best = if (name.endsWith("dimension") && table.size == 2) table[0] to table[1] else largestPhotoSize(table, pixels)
            add("$name: ${best?.let { "up to ${it.first} x ${it.second}" } ?: "nothing larger, ${table.size / 4} entries"}")
            if (best != null && found == null) found = Size(best.first, best.second)
        }
        return found ?: Size(normal.width * 2, normal.height * 2).also { add("Full size guessed as twice the normal photo") }
    }

    /** Takes two photos in a fresh camera session, so a failure cannot affect the next attempt. */
    @SuppressLint("WrongConstant") // The fixed-size usage has no public name.
    private fun attempt(size: Size, format: Int, remosaic: Int?, file: String, add: (String) -> Unit): FramePair? = try {
        withCamera { device ->
            // cameraserver shrinks unlisted sizes unless a stream carries a fixed-size usage such as RenderScript's.
            ImageReader.newInstance(size.width, size.height, format, 2, HardwareBuffer.USAGE_CPU_READ_OFTEN or FIXED_SIZE_USAGE)
                .use { reader -> takePair(device, reader, size, remosaic, file, add) }
        }
    } catch (error: InterruptedException) {
        throw error
    } catch (error: Exception) {
        Log.w(TAG, "Attempt failed", error)
        add("  Failed: ${error.message ?: error}")
        null
    } catch (error: OutOfMemoryError) {
        Log.w(TAG, "Attempt ran out of memory", error)
        add("  Failed: not enough memory")
        null
    }

    private fun takePair(
        device: CameraDevice, reader: ImageReader, size: Size, remosaic: Int?, file: String, add: (String) -> Unit,
    ): FramePair {
        val ready = LinkedBlockingQueue<Unit>()
        reader.setOnImageAvailableListener({ ready.add(Unit) }, handler)
        val session = openSession(device, listOf(surface.holder.surface, reader.surface).map(::OutputConfiguration))
        val preview = request(device, CameraDevice.TEMPLATE_PREVIEW, remosaic).build()
        session.setRepeatingRequest(preview, null, handler)
        // Exposure and focus need a moment to settle in each new session.
        Thread.sleep(SETTLE_MS)

        var frame: FloatArray? = null
        lateinit var settings: TotalCaptureResult
        repeat(2) { index ->
            val taken = CompletableFuture<TotalCaptureResult>()
            session.capture(request(device, CameraDevice.TEMPLATE_STILL_CAPTURE, remosaic).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
                set(CaptureRequest.JPEG_QUALITY, 100)
                set(CaptureRequest.JPEG_ORIENTATION, 0)
            }.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    taken.complete(result)
                }

                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    taken.completeExceptionally(IllegalStateException("the camera dropped the photo, reason ${failure.reason}"))
                }
            }, handler)
            settings = taken.await("the photo's settings")
            checkNotNull(ready.poll(WAIT_S, TimeUnit.SECONDS)) { "no photo arrived within $WAIT_S s" }
            reader.acquireNextImage().use { image ->
                val center = readCenter(image, size, file.takeIf { index == 0 })
                frame?.let { previous -> for (i in center.indices) center[i] -= previous[i] }
                frame = center
            }
        }
        val difference = checkNotNull(frame)
        val readout = settings[CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW]
        add("  Saved $file")
        add("  Readout ${readout?.let { "%.1f ms".format(Locale.ROOT, it / 1e6) } ?: "unknown"}, " +
            "ISO ${settings[CaptureResult.SENSOR_SENSITIVITY]}, " +
            "exposure ${"%.1f ms".format(Locale.ROOT, (settings[CaptureResult.SENSOR_EXPOSURE_TIME] ?: 0) / 1e6)}, " +
            "fine detail ${"%.3f".format(Locale.ROOT, fineDetail(difference, SIDE))}")
        add("  Nothing remosaic status: ${makerStatus(settings)}")
        return FramePair(difference, readout)
    }

    private fun makerStatus(settings: CaptureResult): Any? =
        runCatching { settings[CaptureResult.Key("$REMOSAIC.status", Int::class.javaObjectType)] }
            .recoverCatching { settings[CaptureResult.Key("$REMOSAIC.status", Byte::class.javaObjectType)] }
            .getOrElse { "not available" }

    /** Reads the brightness of the middle [SIDE] pixels, and saves the photo when [file] is given. */
    private fun readCenter(image: Image, wanted: Size, file: String?): FloatArray {
        val plane = image.planes[0]
        if (image.format == ImageFormat.JPEG) {
            val bytes = ByteArray(plane.buffer.remaining()).also(plane.buffer::get)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            checkSize(bounds.outWidth, bounds.outHeight, wanted)
            val decoder = checkNotNull(BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false))
            val pixels = IntArray(SIDE * SIDE)
            try {
                val bitmap = checkNotNull(decoder.decodeRegion(center(wanted), null)) { "the photo could not be read" }
                bitmap.getPixels(pixels, 0, SIDE, 0, 0, SIDE, SIDE)
                bitmap.recycle()
            } finally {
                decoder.recycle()
            }
            if (file != null) save(file, bytes)
            return FloatArray(pixels.size) { (pixels[it] shr 8 and 0xFF).toFloat() }
        }
        checkSize(image.width, image.height, wanted)
        val area = center(wanted)
        val brightness = FloatArray(SIDE * SIDE) { i ->
            val at = (area.top + i / SIDE) * plane.rowStride + (area.left + i % SIDE) * plane.pixelStride
            (plane.buffer.get(at).toInt() and 0xFF).toFloat()
        }
        if (file != null) saveYuv(file, image)
        return brightness
    }

    private fun checkSize(width: Int, height: Int, wanted: Size) =
        check(width == wanted.width && height == wanted.height) { "the phone returned $width x $height instead" }

    private fun center(size: Size): Rect {
        val left = (size.width - SIDE) / 2
        val top = (size.height - SIDE) / 2
        return Rect(left, top, left + SIDE, top + SIDE)
    }

    private fun saveYuv(file: String, image: Image) {
        val width = image.width
        val height = image.height
        val nv21 = ByteArray(width * height * 3 / 2)
        val row = ByteArray(image.planes.maxOf { it.rowStride })
        // NV21 stores full-size brightness, then red and blue differences side by side at half size.
        fun copy(plane: Image.Plane, rows: Int, columns: Int, offset: Int, step: Int) {
            val buffer = plane.buffer
            for (y in 0 until rows) {
                buffer.position(y * plane.rowStride)
                val length = (columns - 1) * plane.pixelStride + 1
                buffer.get(row, 0, length)
                val target = offset + y * width
                for (x in 0 until columns) nv21[target + x * step] = row[x * plane.pixelStride]
            }
        }
        copy(image.planes[0], height, width, 0, 1)
        copy(image.planes[2], height / 2, width / 2, width * height, 2)
        copy(image.planes[1], height / 2, width / 2, width * height + 1, 2)
        savePhoto(file) { uri ->
            checkNotNull(contentResolver.openOutputStream(uri)).use {
                check(YuvImage(nv21, ImageFormat.NV21, width, height, null).compressToJpeg(Rect(0, 0, width, height), 97, it))
            }
            setUpright(uri)
        }
    }

    private fun save(file: String, jpeg: ByteArray) = savePhoto(file) { uri ->
        checkNotNull(contentResolver.openOutputStream(uri)).use { it.write(jpeg) }
        setUpright(uri)
    }

    private fun setUpright(uri: Uri) = checkNotNull(contentResolver.openFileDescriptor(uri, "rw")).use {
        val orientation = PhotoOrientation.entries.first { entry ->
            !entry.mirrored && entry.rotation.toInt() == camera[C.SENSOR_ORIENTATION]
        }
        ExifInterface(it.fileDescriptor).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, orientation.exif.toString())
            saveAttributes()
        }
    }

    private fun request(device: CameraDevice, template: Int, remosaic: Int?): CaptureRequest.Builder =
        device.createCaptureRequest(template).apply {
            addTarget(surface.holder.surface)
            val focus = CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            if (camera[C.CONTROL_AF_AVAILABLE_MODES]?.contains(focus) == true) set(CaptureRequest.CONTROL_AF_MODE, focus)
            if (remosaic != null) {
                // The value's type is not documented, and the wrong one is refused.
                runCatching { set(CaptureRequest.Key("$REMOSAIC.enable", Int::class.javaObjectType), remosaic) }
                    .recoverCatching { set(CaptureRequest.Key("$REMOSAIC.enable", Byte::class.javaObjectType), remosaic.toByte()) }
                    .getOrElse { throw IllegalStateException("the phone refused Nothing's setting (${it.message})") }
            }
        }

    private fun openSession(device: CameraDevice, outputs: List<OutputConfiguration>): CameraCaptureSession {
        val configured = CompletableFuture<CameraCaptureSession>()
        device.createCaptureSession(SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR, outputs, { handler.post(it) },
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(ready: CameraCaptureSession) { configured.complete(ready) }

                override fun onConfigureFailed(failed: CameraCaptureSession) {
                    configured.completeExceptionally(IllegalStateException("the phone refused this photo size"))
                }
            },
        ))
        return configured.await("the camera session")
    }

    private fun <T> withCamera(use: (CameraDevice) -> T): T {
        val opened = open()
        try {
            return use(opened.device)
        } finally {
            opened.device.close()
            // An interrupted step must still wait, or the next one finds the camera busy.
            val interrupted = Thread.interrupted()
            runCatching { opened.closed.get(CLOSE_WAIT_MS, TimeUnit.MILLISECONDS) }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /** Retries, because the main screen releases the camera late and a refused mode can restart the camera service. */
    private fun open(): Opened {
        var last: Exception? = null
        repeat(OPEN_TRIES) {
            try {
                return openOnce()
            } catch (error: InterruptedException) {
                throw error
            } catch (error: Exception) {
                last = error
                Thread.sleep(1000)
            }
        }
        throw IllegalStateException("the camera did not open", last)
    }

    @SuppressLint("MissingPermission") // surfaceChanged checks it.
    private fun openOnce(): Opened {
        val opened = CompletableFuture<CameraDevice>()
        val closed = CompletableFuture<Unit>()
        manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                // Nobody is waiting any more if this returns false.
                if (!opened.complete(device)) device.close()
            }

            override fun onDisconnected(device: CameraDevice) = fail(device, "the camera disconnected")

            override fun onError(device: CameraDevice, error: Int) = fail(device, "camera error $error")

            override fun onClosed(device: CameraDevice) { closed.complete(Unit) }

            private fun fail(device: CameraDevice, reason: String) {
                Log.w(TAG, reason)
                opened.completeExceptionally(IllegalStateException(reason))
                device.close()
            }
        }, handler)
        try {
            return Opened(opened.await("the camera"), closed)
        } catch (error: Exception) {
            if (!opened.cancel(false) && !opened.isCompletedExceptionally) opened.get().close()
            throw error
        }
    }

    private fun <T> CompletableFuture<T>.await(what: String): T = try {
        get(WAIT_S, TimeUnit.SECONDS)
    } catch (error: ExecutionException) {
        throw error.cause as? Exception ?: error
    } catch (_: TimeoutException) {
        throw IllegalStateException("$what did not arrive within $WAIT_S s")
    }

    private fun show(message: String) = runOnUiThread { if (!isDestroyed) status.text = message }

    private companion object {
        const val TAG = "AcuityFullSensor"
        const val REMOSAIC = "com.nothing.camera.remosaic"
        // GRALLOC_USAGE_RENDERSCRIPT
        const val FIXED_SIZE_USAGE = 0x100000L
        const val SIDE = 512
        const val SETTLE_MS = 2500L
        const val WAIT_S = 12L
        const val CLOSE_WAIT_MS = 3000L
        const val OPEN_TRIES = 6
        val FORMATS = listOf("JPEG" to ImageFormat.JPEG, "YUV" to ImageFormat.YUV_420_888)
        val SIZE_TABLES = listOf(
            "nothing.scaler.availableStreamConfigurations",
            "nothing.quadra_cfa.availableStreamConfigurations",
            "org.codeaurora.qcamera3.quadra_cfa.availableStreamConfigurations",
            "org.codeaurora.qcamera3.quadra_cfa.qcfa_dimension",
        )
    }
}
