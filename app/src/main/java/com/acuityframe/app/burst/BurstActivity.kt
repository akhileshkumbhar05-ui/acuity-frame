package com.acuityframe.app.burst

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.Lifecycle
import com.acuityframe.app.R
import com.acuityframe.app.camera.Tilt
import com.acuityframe.app.camera.focusedMm
import com.acuityframe.app.camera.isNewSize
import com.acuityframe.app.camera.lifeSizeZoom
import com.acuityframe.app.camera.savePhoto
import com.acuityframe.app.detail.PhotoOrientation
import com.acuityframe.app.detail.PhotoPoint
import com.acuityframe.app.detail.PhotoReviewActivity
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import kotlin.math.abs

/** Captures a RAW burst, merges it on the phone, and saves it beside the phone's own JPEG. */
@RequiresApi(29)
class BurstActivity : ComponentActivity(), SurfaceHolder.Callback {
    /** The part of one RAW frame that the picture uses. [image] is null once its pixels have been copied. */
    private class Raw(val time: Long, val width: Int, val height: Int, val frame: RawFrame, private val image: Image?) {
        fun close() = image?.close()
    }

    /** Merges the [across] and [down] share of the [sensor] around [center]. All of it is to be shown turned by [orientation]. */
    private class Shot(val sensor: Size, across: Float, down: Float, center: PhotoPoint, val orientation: PhotoOrientation) {
        val columns = middle(sensor.width, across, center.x)
        val rows = middle(sensor.height, down, center.y)
        val whole = columns.count() > sensor.width - 4 && rows.count() > sensor.height - 4
        private val pixels = columns.count() * rows.count()

        /** A small part of the sensor leaves time and memory for more frames and a finer grid. */
        val fine = pixels <= 5_000_000
        val frames = if (fine) (FINE_PIXELS / pixels).coerceIn(FRAMES, 2 * FRAMES) else FRAMES
        val raws = ArrayList<Raw>()
        val results = ArrayList<TotalCaptureResult>()
        var jpeg: ByteArray? = null
        var lost = 0
        var merging = false
    }

    private lateinit var manager: CameraManager
    private lateinit var surface: SurfaceView
    private lateinit var status: TextView
    private lateinit var shutter: View
    private lateinit var cameraId: String
    private lateinit var camera: C
    private lateinit var previewSize: Size
    private val lifeSize by lazy { intent.getBooleanExtra(LIFE_SIZE, false) }
    private lateinit var root: View
    private val merging = Executors.newSingleThreadExecutor()

    // Everything below is used only on the camera thread.
    private val thread = HandlerThread("burst-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private var generation = 0
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var rawReader: ImageReader? = null
    private var jpegReader: ImageReader? = null
    private var focusArea: MeteringRectangle? = null

    /** What was tapped on the main screen, as a share of the unzoomed sensor. */
    private var focusCenter: PhotoPoint? = null
    private var zoom = 1f

    /** Set when the shutter was already pressed on the main screen. */
    private var takeNow = false
    private var previewFrames = 0
    private var subjectMm: Double? = null
    private var metered: CaptureResult? = null
    private var shot: Shot? = null
    private var whenFocused: ((Boolean) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_burst)
        lifecycle.addObserver(Tilt(this))
        status = findViewById(R.id.burst_status)
        shutter = findViewById(R.id.burst_shutter)
        shutter.isEnabled = false
        surface = findViewById(R.id.burst_preview)
        root = findViewById(R.id.burst_root)
        zoom = intent.getFloatExtra(ZOOM, 1f)
        takeNow = savedInstanceState == null && intent.getBooleanExtra(TAKE_NOW, false)
        findViewById<View>(R.id.burst_back).setOnClickListener { finish() }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }

        manager = getSystemService(CameraManager::class.java)
        cameraId = burstCamera(this) ?: run {
            status.setText(R.string.burst_unsupported)
            return
        }
        camera = manager.getCameraCharacteristics(cameraId)
        previewSize = checkNotNull(camera[C.SCALER_STREAM_CONFIGURATION_MAP]).getOutputSizes(SurfaceHolder::class.java)
            .filter { it.width * 3 == it.height * 4 && it.width <= 1920 }
            .maxByOrNull { it.width } ?: Size(640, 480)
        shutter.setOnClickListener {
            shutter.isEnabled = false
            handler.post(::takeBurst)
        }
        surface.setOnTouchListener { view, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                view.performClick()
                val point = PhotoPoint(event.x / view.width, event.y / view.height)
                handler.post { focusAt(point) }
            }
            true
        }
        surface.holder.setFixedSize(previewSize.width, previewSize.height)
        surface.holder.addCallback(this)
        // The preview stream is 4:3 and this screen is locked to portrait.
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val filling = (root.height - root.paddingTop - root.paddingBottom) * 3 / 4
            // Life size fills the screen like the main viewfinder, so the sides extend past it.
            val width = if (lifeSize) maxOf(root.width, filling) else minOf(root.width, filling)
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
        if (width != previewSize.width || height != previewSize.height) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            status.setText(R.string.camera_permission_needed)
            return
        }
        status.setText(R.string.camera_starting)
        handler.post { if (device == null) waitForCamera(++generation) }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        shutter.isEnabled = false
        handler.post(::closeCamera)
    }

    /** The main screen releases the camera in the background, so opening it straight away could fail. */
    private fun waitForCamera(attempt: Int) {
        manager.registerAvailabilityCallback(object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(id: String) {
                if (id != cameraId) return
                manager.unregisterAvailabilityCallback(this)
                if (attempt == generation) openCamera(attempt)
            }
        }, handler)
    }

    @SuppressLint("MissingPermission") // surfaceChanged checks it.
    private fun openCamera(attempt: Int) = guard {
        manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(opened: CameraDevice) {
                if (attempt != generation) {
                    opened.close()
                    return
                }
                device = opened
                guard { startSession(opened, attempt) }
            }

            override fun onDisconnected(lost: CameraDevice) = lost.close()

            override fun onError(failed: CameraDevice, error: Int) {
                Log.w(TAG, "Camera error $error")
                failed.close()
                show(R.string.camera_unavailable, ready = false)
            }
        }, handler)
    }

    private fun startSession(opened: CameraDevice, attempt: Int) {
        val map = checkNotNull(camera[C.SCALER_STREAM_CONFIGURATION_MAP])
        fun largest(format: Int) = map.getOutputSizes(format).maxBy { it.width.toLong() * it.height }
        val raw = largest(ImageFormat.RAW_SENSOR).let {
            ImageReader.newInstance(it.width, it.height, ImageFormat.RAW_SENSOR, FRAMES)
        }
        val jpeg = largest(ImageFormat.JPEG).let { ImageReader.newInstance(it.width, it.height, ImageFormat.JPEG, 1) }
        rawReader = raw
        jpegReader = jpeg
        raw.setOnImageAvailableListener({ reader ->
            val image = reader.acquireNextImage() ?: return@setOnImageAvailableListener
            val current = shot
            if (current == null || current.merging) image.close() else current.raws.add(cropped(image, current))
            finishShot()
        }, handler)
        jpeg.setOnImageAvailableListener({ reader ->
            reader.acquireNextImage()?.use { image ->
                val buffer = image.planes[0].buffer
                shot?.jpeg = ByteArray(buffer.remaining()).also(buffer::get)
            }
            finishShot()
        }, handler)

        val outputs = listOf(surface.holder.surface, raw.surface, jpeg.surface).map(::OutputConfiguration)
        opened.createCaptureSession(SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR, outputs, { handler.post(it) },
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(ready: CameraCaptureSession) {
                    if (attempt != generation) return
                    session = ready
                    previewFrames = 0
                    guard {
                        if (takeNow && intent.hasExtra(FOCUS_X)) {
                            // The main viewfinder always fills the screen, so its sides extend past it.
                            val shown = root.width / (maxOf(root.height, root.width * 4 / 3) * 0.75f)
                            val across = 0.5f + (intent.getFloatExtra(FOCUS_X, 0.5f) - 0.5f) * shown
                            val point = PhotoPoint(across, intent.getFloatExtra(FOCUS_Y, 0.5f))
                            focusArea = focusArea(point)
                            focusCenter = orientation().rawPoint(point)
                        }
                        ready.setRepeatingRequest(preview().build(), previewResults, handler)
                        show(if (takeNow) R.string.burst_hold_still else R.string.camera_tap_to_focus, ready = !takeNow)
                    }
                }

                override fun onConfigureFailed(failed: CameraCaptureSession) =
                    show(R.string.camera_unavailable, ready = false)
            },
        ))
    }

    private fun preview(): CaptureRequest.Builder =
        checkNotNull(device).createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(surface.holder.surface)
            applyFocusAndZoom()
        }

    /** How much of the preview's width is on the screen. */
    private fun shownWidth() = (root.width.toFloat() / surface.width).coerceAtMost(1f)

    /** The part of the sensor that the preview stream covers. */
    private fun previewArea(): Rect {
        val sensor = checkNotNull(camera[C.SENSOR_INFO_ACTIVE_ARRAY_SIZE])
        val columns = middle(sensor.width(), 1 / zoom)
        val rows = middle(sensor.height(), 1 / zoom)
        return Rect(columns.first, rows.first, columns.last + 1, rows.last + 1)
    }

    // RAW frames always cover the whole sensor, whatever the zoom.
    private fun cropped(image: Image, shot: Shot): Raw {
        val width = shot.columns.count()
        val height = shot.rows.count()
        val plane = image.planes[0]
        val stride = plane.rowStride / 2
        val pixels = plane.buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
            .apply { position(shot.rows.first * stride + shot.columns.first) }.slice()
        val frame = RawFrame(pixels, stride)
        if (!shot.fine) return Raw(image.timestamp, width, height, frame, image)
        // The camera only has a few full-size buffers to lend.
        val copy = ShortArray(width * height)
        for (y in 0 until height) frame.readRow(y, copy, y * width, width)
        val time = image.timestamp
        image.close()
        return Raw(time, width, height, RawFrame(ShortBuffer.wrap(copy), width), null)
    }

    private fun CaptureRequest.Builder.applyFocusAndZoom() {
        set(CaptureRequest.SCALER_CROP_REGION, previewArea())
        val area = focusArea
        val wanted = if (area == null) CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE else CameraMetadata.CONTROL_AF_MODE_AUTO
        if (camera[C.CONTROL_AF_AVAILABLE_MODES]?.contains(wanted) == true) set(CaptureRequest.CONTROL_AF_MODE, wanted)
        if (area != null) {
            if ((camera[C.CONTROL_MAX_REGIONS_AF] ?: 0) > 0) set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(area))
            if ((camera[C.CONTROL_MAX_REGIONS_AE] ?: 0) > 0) set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(area))
        }
    }

    private val previewResults = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            metered = result
            focusedMm(camera, result)?.let { subjectMm = it }
            applySize()
            if (takeNow && whenFocused == null && (++previewFrames > SETTLE_FRAMES || settled(result))) {
                takeNow = false
                guard { lockFocus { captureFrames() } }
            }
            // Results still in flight from an earlier focus request would report the old lock.
            if (whenFocused == null || request.tag !== whenFocused) return
            when (result[CaptureResult.CONTROL_AF_STATE]) {
                CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED -> settleFocus(true)
                CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> settleFocus(false)
            }
        }
    }

    /** The camera has just opened, so its exposure and color balance need a moment. */
    private fun settled(result: CaptureResult): Boolean {
        val exposure = result[CaptureResult.CONTROL_AE_STATE]
        val color = result[CaptureResult.CONTROL_AWB_STATE]
        return (exposure == CameraMetadata.CONTROL_AE_STATE_CONVERGED || exposure == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED) &&
            color == CameraMetadata.CONTROL_AWB_STATE_CONVERGED
    }

    /** Keeps things on the screen as large as they look past its edge. */
    private fun applySize() {
        if (!lifeSize || surface.height == 0 || shot != null || whenFocused != null) return
        val wanted = lifeSizeZoom(camera, resources.displayMetrics, surface.height, subjectMm) ?: return
        val allowed = wanted.coerceIn(1f, maxOf(1f, camera[C.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM] ?: 1f))
        if (!isNewSize(allowed, zoom)) return
        zoom = allowed
        guard { session?.setRepeatingRequest(preview().build(), previewResults, handler) }
    }

    private fun settleFocus(focused: Boolean) {
        val action = whenFocused ?: return
        whenFocused = null
        guard { action(focused) }
    }

    /** Runs [action] once focus locks, or after a short wait on cameras that never report a lock. */
    private fun lockFocus(action: (Boolean) -> Unit) {
        val active = session ?: return
        whenFocused = action
        active.capture(preview().apply {
            set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
        }.build(), null, handler)
        active.setRepeatingRequest(preview().apply { setTag(action) }.build(), previewResults, handler)
        handler.postDelayed({ if (whenFocused === action) settleFocus(false) }, FOCUS_WAIT_MS)
    }

    private fun focusAt(point: PhotoPoint) = guard {
        if (session == null || shot != null || whenFocused != null) return@guard
        focusArea = focusArea(point)
        show(R.string.burst_focusing, ready = false)
        lockFocus { focused -> show(if (focused) R.string.burst_focused else R.string.burst_not_focused, ready = true) }
    }

    /** The part of the sensor around [point] in the preview. */
    private fun focusArea(point: PhotoPoint): MeteringRectangle {
        val sensor = checkNotNull(camera[C.SENSOR_INFO_ACTIVE_ARRAY_SIZE])
        val raw = orientation().rawPoint(point)
        val shown = previewArea()
        val side = shown.width() / 12
        return MeteringRectangle(
            (shown.left + raw.x * shown.width()).toInt().minus(side / 2).coerceIn(0, sensor.width() - side),
            (shown.top + raw.y * shown.height()).toInt().minus(side / 2).coerceIn(0, sensor.height() - side),
            side, side, MeteringRectangle.METERING_WEIGHT_MAX,
        )
    }

    private fun takeBurst() = guard {
        if (session == null || shot != null || whenFocused != null) return@guard
        show(R.string.burst_hold_still, ready = false)
        // A tapped focus is already locked. Continuous focus must be stopped before the burst.
        if (focusArea != null) captureFrames() else lockFocus { captureFrames() }
    }

    private fun captureFrames() {
        val active = session ?: return
        // The focus that just locked may have changed the distance.
        applySize()
        val raw = checkNotNull(rawReader)
        // The sensor lies on its side, so its rows run across the screen.
        val current = if (lifeSize || focusCenter == null) {
            Shot(Size(raw.width, raw.height), 1 / zoom, shownWidth() / zoom, PhotoPoint(0.5f, 0.5f), orientation(Tilt.turn))
        } else {
            // The preview shows everything, and only what was tapped is merged, as much as fills the screen at life size.
            val shownHeight = maxOf(root.height, root.width * 4 / 3)
            val close = (lifeSizeZoom(camera, resources.displayMetrics, shownHeight, subjectMm) ?: 1f).coerceAtLeast(CLOSEST)
            Shot(
                Size(raw.width, raw.height), 1 / close, root.width / (shownHeight * 0.75f) / close,
                checkNotNull(focusCenter), orientation(Tilt.turn),
            )
        }
        shot = current
        fun still(target: Surface, change: CaptureRequest.Builder.() -> Unit) =
            checkNotNull(device).createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(target)
                applyFocusAndZoom()
                // Frames can only be averaged if they share one exposure and color balance.
                set(CaptureRequest.CONTROL_AE_LOCK, true)
                set(CaptureRequest.CONTROL_AWB_LOCK, true)
                set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                change()
            }.build()
        // First, while the camera still has its own exposure.
        val phone = still(checkNotNull(jpegReader).surface) {
            set(CaptureRequest.JPEG_ORIENTATION, current.orientation.rotation.toInt())
            set(CaptureRequest.JPEG_QUALITY, 97)
            // It also provides the surroundings.
            set(CaptureRequest.SCALER_CROP_REGION, camera[C.SENSOR_INFO_ACTIVE_ARRAY_SIZE]?.let { Rect(0, 0, it.width(), it.height()) })
        }
        val frames = List(current.frames) { still(raw.surface) { darken() } }
        active.captureBurst(listOf(phone) + frames, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                if (request !== phone) current.results.add(result)
                finishShot()
            }

            override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                if (request !== phone) current.lost++
                finishShot()
            }
        }, handler)
        handler.postDelayed({ if (shot === current) finishShot(timedOut = true) }, CAPTURE_WAIT_MS)
    }

    /** Leaves the exposure alone on cameras without manual control. */
    private fun CaptureRequest.Builder.darken() {
        val manual = camera[C.REQUEST_AVAILABLE_CAPABILITIES]
            ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
        val lowest = camera[C.SENSOR_INFO_SENSITIVITY_RANGE]?.lower
        val sensitivity = metered?.get(CaptureResult.SENSOR_SENSITIVITY)
        val nanos = metered?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val frame = metered?.get(CaptureResult.SENSOR_FRAME_DURATION)
        if (!manual || lowest == null || sensitivity == null || nanos == null || frame == null) return
        val (lowered, shortened) = burstExposure(sensitivity, nanos, lowest)
        set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        set(CaptureRequest.SENSOR_SENSITIVITY, lowered)
        set(CaptureRequest.SENSOR_EXPOSURE_TIME, shortened)
        set(CaptureRequest.SENSOR_FRAME_DURATION, frame)
    }

    private fun finishShot(timedOut: Boolean = false) {
        val current = shot?.takeUnless { it.merging } ?: return
        val complete = current.raws.size + current.lost >= current.frames &&
            current.results.size + current.lost >= current.frames && current.jpeg != null
        if (!complete && !timedOut) return
        current.merging = true
        if (focusArea == null) resumeContinuousFocus()
        show(R.string.burst_merging, ready = false)
        merging.execute {
            val started = SystemClock.elapsedRealtime()
            var saved: Uri? = null
            val message = try {
                val (merged, photo) = mergeAndSave(current)
                saved = photo
                val seconds = (SystemClock.elapsedRealtime() - started) / 1000.0
                Log.d(TAG, "Merged $merged frames in $seconds s")
                getString(R.string.burst_saved, merged, seconds)
            } catch (error: Exception) {
                Log.w(TAG, "Could not merge burst", error)
                getString(R.string.burst_failed)
            } catch (error: OutOfMemoryError) {
                Log.w(TAG, "Not enough memory to merge burst", error)
                getString(R.string.burst_failed)
            } finally {
                current.raws.forEach(Raw::close)
            }
            handler.post {
                if (shot === current) {
                    shot = null
                    show(message, ready = session != null)
                    showPhoto(saved, message)
                }
            }
        }
    }

    private fun showPhoto(photo: Uri?, message: String) = runOnUiThread {
        if (!lifeSize && !intent.getBooleanExtra(TAKE_NOW, false) || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@runOnUiThread
        if (photo == null) Toast.makeText(this, message, Toast.LENGTH_LONG).show() else {
            setResult(RESULT_OK, Intent().setData(photo))
            startActivity(PhotoReviewActivity.savedPhoto(this, photo, message))
        }
        if (intent.getBooleanExtra(TAKE_NOW, false)) finish()
    }

    private fun resumeContinuousFocus() = guard {
        session?.capture(preview().apply {
            set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
        }.build(), null, handler)
    }

    private fun mergeAndSave(shot: Shot): Pair<Int, Uri> {
        val name = "AcuityFrame_${System.currentTimeMillis()}"
        // Saved first so a failed merge never costs the photo.
        shot.jpeg?.let { bytes -> savePhoto("${name}_phone.jpg") { uri ->
            checkNotNull(contentResolver.openOutputStream(uri)).use { it.write(bytes) }
        } }

        val pairs = shot.raws.mapNotNull { raw ->
            shot.results.firstOrNull { it[CaptureResult.SENSOR_TIMESTAMP] == raw.time }?.let { raw to it }
        }
        check(pairs.isNotEmpty()) { "No RAW frame arrived with its settings" }
        fun light(result: CaptureResult) =
            (result[CaptureResult.SENSOR_EXPOSURE_TIME] ?: 1L).toDouble() * (result[CaptureResult.SENSOR_SENSITIVITY] ?: 1)
        val expected = light(pairs.last().second)
        val usable = pairs.filter { abs(light(it.second) / expected - 1) < 0.02 }

        val settings = usable.last().second
        val format = rawFormat(usable.last().first, settings)
        val steps = StringBuilder()
        var step = SystemClock.elapsedRealtime()
        fun done(name: String) {
            val now = SystemClock.elapsedRealtime()
            steps.append(if (steps.isEmpty()) "" else ", ").append(name).append(" %.1f".format((now - step) / 1000.0))
            step = now
        }
        val scale = if (shot.fine) 2 else 1
        // The phone's photo is unpacked while the frames are aligned.
        val unpacked = CompletableFuture.supplyAsync { unpack(shot, format.width * scale / 2) }
        val merger = BurstMerger(format, usable.map { it.first.frame }, scale)
        val scene = unpacked.get()
        done("align")
        val phone = scene?.let {
            // The part that was merged. Half size is enough to read its look.
            fun share(part: IntRange, size: Int, of: Int) = (part.first.toLong() * of / size).toInt() to part.count() * of / size
            val (left, width) = share(shot.columns, shot.sensor.width, it.width)
            val (top, height) = share(shot.rows, shot.sensor.height, it.height)
            Bitmap.createScaledBitmap(Bitmap.createBitmap(it, left, top, width, height), merger.width / 2, merger.height / 2, true)
        }
        var bitmap = renderBurst(merger, format, colors(settings, shot), phone)
        done("merge")
        if (shot.fine) {
            try {
                bringOutDetail(bitmap, assets)
            } catch (error: Exception) {
                Log.w(TAG, "Could not bring out detail", error)
            } catch (error: LinkageError) {
                Log.w(TAG, "Could not bring out detail", error)
            }
            done("detail")
        }
        var detailPart: String? = null
        if (scene != null && !shot.whole) {
            try {
                val sensor = shot.sensor
                val (whole, part) =
                    placeInScene(bitmap, scene, sensor.width, sensor.height, shot.columns, shot.rows, scale)
                bitmap = whole
                detailPart = part.note()
            } catch (error: OutOfMemoryError) {
                Log.w(TAG, "Not enough memory to keep the whole scene", error)
            }
            done("scene")
        }
        val photo = try {
            savePhoto("${name}_burst.jpg") { uri ->
                checkNotNull(contentResolver.openOutputStream(uri)).use {
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) { "Could not encode burst photo" }
                }
                checkNotNull(contentResolver.openFileDescriptor(uri, "rw")).use {
                    ExifInterface(it.fileDescriptor).apply {
                        setAttribute(ExifInterface.TAG_ORIENTATION, shot.orientation.exif.toString())
                        detailPart?.let { part -> setAttribute(ExifInterface.TAG_USER_COMMENT, part) }
                        saveAttributes()
                    }
                }
            }
        } finally {
            bitmap.recycle()
        }
        done("save")
        lastMergeSteps = steps.toString()
        return usable.size to photo
    }

    /** The phone's own photo as the sensor lies. One that only shows how the merged photo should look can be [enough] pixels wide. */
    private fun unpack(shot: Shot, enough: Int): Bitmap? = shot.jpeg?.let { bytes ->
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        options.inJustDecodeBounds = false
        options.inSampleSize = if (shot.whole) maxOf(options.outWidth, options.outHeight) / enough else 1
        val photo = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        // Some phones turn the pixels upright instead of tagging the file, but RAW is never turned.
        val turned = shot.orientation.rotation - ExifInterface(bytes.inputStream()).rotationDegrees
        if (turned == 0f) return photo
        Bitmap.createBitmap(photo, 0, 0, photo.width, photo.height, Matrix().apply { setRotate(-turned) }, false)
    }

    private fun rawFormat(raw: Raw, settings: CaptureResult): RawFormat {
        val colors = when (camera[C.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT]) {
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> intArrayOf(0, 1, 1, 2)
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> intArrayOf(1, 0, 2, 1)
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> intArrayOf(1, 2, 0, 1)
            CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> intArrayOf(2, 1, 1, 0)
            else -> error("Unsupported color filter")
        }
        val black = settings[CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL] ?: FloatArray(4) { i ->
            (camera[C.SENSOR_BLACK_LEVEL_PATTERN]?.getOffsetForIndex(i % 2, i / 2) ?: 0).toFloat()
        }
        val white = settings[CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL] ?: checkNotNull(camera[C.SENSOR_INFO_WHITE_LEVEL])
        val noise = settings[CaptureResult.SENSOR_NOISE_PROFILE]
        return RawFormat(
            raw.width, raw.height, colors, black, white.toFloat(),
            noise?.map { it.first }?.average()?.toFloat() ?: 1e-4f,
            noise?.map { it.second }?.average()?.toFloat() ?: 1e-6f,
        )
    }

    private fun colors(settings: CaptureResult, shot: Shot): ColorRendering {
        val gains = checkNotNull(settings[CaptureResult.COLOR_CORRECTION_GAINS])
        val matrix = checkNotNull(settings[CaptureResult.COLOR_CORRECTION_TRANSFORM])
        return ColorRendering(
            floatArrayOf(gains.red, (gains.greenEven + gains.greenOdd) / 2, gains.blue),
            FloatArray(9) { matrix.getElement(it % 3, it / 3).toFloat() },
            settings[CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP]
                .takeIf { camera[C.SENSOR_INFO_LENS_SHADING_APPLIED] != true },
            shot.columns.first.toFloat() / shot.sensor.width,
            shot.rows.first.toFloat() / shot.sensor.height,
            shot.columns.count().toFloat() / shot.sensor.width,
            shot.rows.count().toFloat() / shot.sensor.height,
        )
    }

    /** How the sensor's picture has to be turned while the phone is turned by [turn] degrees. */
    private fun orientation(turn: Int = 0): PhotoOrientation = PhotoOrientation.entries.first {
        !it.mirrored && it.rotation.toInt() == (checkNotNull(camera[C.SENSOR_ORIENTATION]) + turn) % 360
    }

    private fun closeCamera() {
        generation++
        whenFocused = null
        focusArea = null
        subjectMm = null
        shot?.takeUnless { it.merging }?.raws?.forEach(Raw::close)
        shot = null
        session = null
        device?.close()
        device = null
        val readers = listOfNotNull(rawReader, jpegReader)
        rawReader = null
        jpegReader = null
        // A merge may still be reading these buffers, and closing the reader would free them.
        merging.execute { readers.forEach(ImageReader::close) }
    }

    private fun guard(action: () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            Log.w(TAG, "Camera request failed", error)
            show(R.string.camera_unavailable, ready = false)
        }
    }

    private fun show(message: Int, ready: Boolean) =
        show(getString(message), ready, working = !ready && message != R.string.camera_unavailable)

    private fun show(message: String, ready: Boolean, working: Boolean = false) = runOnUiThread {
        if (!isDestroyed) {
            status.text = message
            shutter.isEnabled = ready
            findViewById<View>(R.id.burst_busy).visibility = if (working) View.VISIBLE else View.GONE
        }
    }

    override fun onDestroy() {
        handler.post {
            closeCamera()
            merging.shutdown()
            thread.quitSafely()
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AcuityBurst"
        private const val FRAMES = 8
        private const val FINE_PIXELS = 36_000_000
        private const val SETTLE_FRAMES = 45

        /** Merging a larger part than this would take several seconds longer. */
        private const val CLOSEST = 1.5f
        private const val LIFE_SIZE = "lifeSize"
        private const val ZOOM = "zoom"
        private const val TAKE_NOW = "takeNow"
        private const val FOCUS_X = "focusX"
        private const val FOCUS_Y = "focusY"

        fun open(context: Context, lifeSize: Boolean): Intent =
            Intent(context, BurstActivity::class.java).putExtra(LIFE_SIZE, lifeSize)

        /** Takes a photo straight away, focused on [focus] in the main viewfinder, and returns its address. */
        internal fun takePhoto(context: Context, lifeSize: Boolean, zoom: Float, focus: PhotoPoint?): Intent =
            open(context, lifeSize).putExtra(TAKE_NOW, true).putExtra(ZOOM, zoom).apply {
                if (focus != null) putExtra(FOCUS_X, focus.x).putExtra(FOCUS_Y, focus.y)
            }
        private const val FOCUS_WAIT_MS = 2000L
        private const val CAPTURE_WAIT_MS = 8000L

        /** The back camera to use for RAW bursts, or null when this phone does not offer one. */
        fun burstCamera(context: Context): String? {
            val manager = context.getSystemService(CameraManager::class.java)
            return manager.cameraIdList.firstOrNull { id ->
                val camera = manager.getCameraCharacteristics(id)
                val capabilities = camera[C.REQUEST_AVAILABLE_CAPABILITIES] ?: IntArray(0)
                camera[C.LENS_FACING] == CameraMetadata.LENS_FACING_BACK &&
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in capabilities &&
                    CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE in capabilities
            }
        }
    }
}
