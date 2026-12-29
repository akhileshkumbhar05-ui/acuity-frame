package com.acuityframe.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.View
import android.widget.Button
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.lifecycle.Lifecycle
import com.acuityframe.app.attention.LearnedAttentionPolicy
import com.acuityframe.app.attention.PolicyDocument
import com.acuityframe.app.burst.BurstActivity
import com.acuityframe.app.camera.AttentionAnalyzer
import com.acuityframe.app.camera.FocusOverlay
import com.acuityframe.app.camera.LiveDepthEstimator
import com.acuityframe.app.camera.FullSensorActivity
import com.acuityframe.app.camera.SteadyEffect
import com.acuityframe.app.camera.SteadyView
import com.acuityframe.app.camera.cameraReport
import com.acuityframe.app.camera.focusedMm
import com.acuityframe.app.camera.isNewSize
import com.acuityframe.app.camera.lifeSizeZoom
import com.acuityframe.app.camera.showReport
import com.acuityframe.app.depth.DepthLabActivity
import com.acuityframe.app.detail.PhotoOrientation
import com.acuityframe.app.detail.PhotoPoint
import com.acuityframe.app.detail.PhotoReviewActivity
import com.acuityframe.app.update.UpdateController
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

class MainActivity : ComponentActivity() {
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private lateinit var updates: UpdateController
    private lateinit var previewView: PreviewView
    private lateinit var focusOverlay: FocusOverlay
    private lateinit var status: TextView
    private lateinit var permissionButton: Button
    private lateinit var shutterButton: Button
    private lateinit var modeButton: Button
    private lateinit var policyButton: Button
    private lateinit var depthButton: Button
    private lateinit var burstButton: Button
    private lateinit var sizeSwitch: Switch
    private lateinit var liveDepth: LiveDepthEstimator
    private val selectedPolicy = AtomicReference<LearnedAttentionPolicy?>()
    private var policyDocument: String? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var lens: CameraCharacteristics? = null

    /** How far away the camera is focused, once the phone has said so. */
    private var subjectMm: Double? = null
    private var previewUseCase: Preview? = null
    private var analysis: ImageAnalysis? = null
    private var photoCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var videoMode = false
    private var startingVideo = false
    private var finishingVideo = false
    private var recording: Recording? = null
    private var savingPhoto = false
    private var lastPhoto: Uri? = null
    private var frontCamera = false

    /** Holds the viewfinder and recordings still, or null while the plain one is used. */
    private var steadyView: SteadyView? = null
    private var canSteady = true
    private var startingCamera = false
    private var permissionRequested = false

    private val requestPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else showPermission()
    }
    private val requestStorage = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) useShutter() else showCameraMessage(R.string.photo_storage_needed)
    }

    private val chooseReviewPhoto = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) startActivity(PhotoReviewActivity.savedPhoto(this, uri))
    }

    private val openScreen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.data?.let { lastPhoto = it }
    }

    private val choosePolicyFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importPolicy(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        updates = UpdateController(this)
        liveDepth = LiveDepthEstimator(this)
        setContentView(R.layout.activity_main)
        previewView = findViewById(R.id.camera_preview)
        focusOverlay = findViewById(R.id.focus_overlay)
        status = findViewById(R.id.camera_status)
        permissionButton = findViewById(R.id.camera_permission)
        shutterButton = findViewById(R.id.camera_shutter)
        shutterButton.setOnClickListener { useShutter() }
        videoMode = savedInstanceState?.getBoolean("videoMode") ?: false
        modeButton = findViewById(R.id.camera_mode)
        modeButton.setOnClickListener {
            videoMode = !videoMode
            releaseCamera()
            startCamera()
        }
        focusOverlay.onInspect = { point -> capturePreviewDetail(focusOverlay.inPicture(point)) }
        focusOverlay.inPicture = { point ->
            steadyView?.let {
                it.anchor = point
                it.inPicture(point)
            } ?: point
        }
        lastPhoto = savedInstanceState?.getString("lastPhoto")?.let(Uri::parse)
        findViewById<Button>(R.id.review_photo).setOnClickListener {
            val uri = lastPhoto
            if (uri == null) chooseReviewPhoto.launch(arrayOf("image/jpeg"))
            else if (!savingPhoto) startActivity(PhotoReviewActivity.savedPhoto(this, uri))
        }
        depthButton = findViewById(R.id.open_depth_lab)
        depthButton.setOnClickListener { openCameraScreen(Intent(this, DepthLabActivity::class.java)) }
        burstButton = findViewById(R.id.open_burst)
        burstButton.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 29) openCameraScreen(BurstActivity.open(this, sizeSwitch.isChecked))
        }
        sizeSwitch = findViewById(R.id.camera_size)
        sizeSwitch.setOnCheckedChangeListener { _, _ -> applySize() }
        findViewById<Button>(R.id.check_updates).setOnClickListener { updates.check(manual = true) }
        findViewById<Button>(R.id.camera_check).setOnClickListener { checkCamera() }
        policyButton = findViewById(R.id.camera_policy)
        policyButton.setOnClickListener { showPolicyChoices() }
        savedInstanceState?.getString("policyDocument")?.let { text ->
            applyPolicy(text, PolicyDocument.parse(text))
        }
        previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        previewView.previewStreamState.observe(this) { state ->
            val streaming = state == PreviewView.StreamState.STREAMING
            focusOverlay.setStreaming(streaming)
            if (streaming) showViewfinderStatus()
            updateShutter()
        }
        permissionRequested = savedInstanceState?.getBoolean("cameraPermissionRequested") ?: false
        permissionButton.setOnClickListener {
            if (permissionRequested && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            } else {
                permissionRequested = true
                requestPermission.launch(Manifest.permission.CAMERA)
            }
        }

        val root = findViewById<View>(R.id.camera_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safeArea = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom)
            insets
        }
    }

    override fun onResume() {
        super.onResume()
        updates.check()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            showPermission()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("cameraPermissionRequested", permissionRequested)
        outState.putString("policyDocument", policyDocument)
        outState.putString("lastPhoto", lastPhoto?.toString())
        outState.putBoolean("videoMode", videoMode)
        super.onSaveInstanceState(outState)
    }

    private fun checkCamera() {
        analysisExecutor.execute {
            val report = runCatching { cameraReport(this) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                report.onSuccess(::showCameraReport).onFailure { error ->
                    Log.w("AcuityCamera", "Could not read camera capabilities", error)
                    showCameraMessage(R.string.camera_unavailable)
                }
            }
        }
    }

    private fun showCameraReport(report: String) = showReport(R.string.camera_check, report) {
        if (Build.VERSION.SDK_INT >= 29 && BurstActivity.burstCamera(this@MainActivity) != null) {
            setNeutralButton(R.string.full_sensor_test) { _, _ -> openCameraScreen(Intent(this@MainActivity, FullSensorActivity::class.java)) }
        }
    }

    private fun showPolicyChoices() {
        AlertDialog.Builder(this)
            .setTitle(R.string.policy_choose)
            .setItems(arrayOf(getString(R.string.policy_use_baseline), getString(R.string.policy_import))) { _, item ->
                if (item == 0) applyPolicy(null, null) else choosePolicyFile.launch(arrayOf("*/*"))
            }
            .show()
    }

    private fun applySize() {
        val camera = camera ?: return
        val limits = camera.cameraInfo.zoomState.value ?: return
        val wanted = if (sizeSwitch.isChecked) lifeSizeZoom() else 1f
        val distance = subjectMm
        sizeSwitch.text = when {
            wanted == null || wanted !in limits.minZoomRatio..limits.maxZoomRatio -> getString(R.string.size_unavailable)
            !sizeSwitch.isChecked || distance == null -> getString(R.string.size_life)
            distance > 5000 -> getString(R.string.size_life_far)
            else -> getString(R.string.size_life_distance, distance / 1000)
        }
        val size = (wanted ?: 1f).coerceIn(limits.minZoomRatio, limits.maxZoomRatio)
        // Part of the zoom is left to the viewfinder, which needs the border it hides to hold the picture still.
        val crop = if (steadyView == null) 1f else size.coerceIn(1f, STEADY_CROP)
        val zoom = size / crop
        // Changing size in the middle of a recording would look like a jump.
        if (recording != null) return
        steadyView?.crop = crop
        if (isNewSize(zoom, limits.zoomRatio)) camera.cameraControl.setZoomRatio(zoom)
    }

    private fun lifeSizeZoom(): Float? {
        val lens = lens ?: return null
        val stream = previewUseCase?.resolutionInfo?.resolution ?: return null
        // The preview fills the view, so one of its sides can extend past the screen.
        val long = maxOf(previewView.width, previewView.height)
        val short = minOf(previewView.width, previewView.height)
        val shown = maxOf(long, short * maxOf(stream.width, stream.height) / minOf(stream.width, stream.height))
        return lifeSizeZoom(lens, resources.displayMetrics, shown, subjectMm)
    }

    private val focusResults = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            runOnUiThread {
                val distance = lens?.let { focusedMm(it, result) }
                if (distance == null || distance == subjectMm) return@runOnUiThread
                subjectMm = distance
                applySize()
            }
        }
    }

    private fun importPolicy(uri: Uri) {
        policyButton.isEnabled = false
        analysisExecutor.execute {
            try {
                val text = checkNotNull(contentResolver.openInputStream(uri)).use(PolicyDocument::read)
                val policy = PolicyDocument.parse(text)
                runOnUiThread {
                    if (!isDestroyed) {
                        applyPolicy(text, policy)
                        policyButton.isEnabled = true
                    }
                }
            } catch (error: Exception) {
                Log.w("AcuityCamera", "Could not import attention policy", error)
                runOnUiThread {
                    if (!isDestroyed) {
                        policyButton.isEnabled = true
                        Toast.makeText(this, R.string.policy_invalid, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun applyPolicy(text: String?, policy: LearnedAttentionPolicy?) {
        policyDocument = text
        selectedPolicy.set(policy)
        policyButton.setText(if (policy == null) R.string.policy_baseline else R.string.policy_learned)
    }

    private fun showPermission() {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            status.setText(R.string.camera_unavailable)
            return
        }
        val needsSettings = permissionRequested && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        permissionButton.setText(if (needsSettings) R.string.camera_settings else R.string.camera_permission)
        permissionButton.visibility = View.VISIBLE
        status.setText(R.string.camera_permission_needed)
    }

    private fun startCamera() {
        if (startingCamera || previewUseCase != null) return
        startingCamera = true
        permissionButton.visibility = View.GONE
        status.setText(R.string.camera_starting)
        updateShutter()
        previewView.doOnLayout {
            val future = ProcessCameraProvider.getInstance(this)
            future.addListener({
                if (isDestroyed || isFinishing) return@addListener
                try {
                    try {
                        bindCamera(future.get())
                    } catch (error: RuntimeException) {
                        // Some phones may only refuse the steady viewfinder.
                        if (!canSteady) throw error
                        stopSteadying(error)
                        bindCamera(future.get())
                    }
                } catch (error: Exception) {
                    Log.w("AcuityCamera", "Could not start camera", error)
                    status.setText(R.string.camera_unavailable)
                } finally {
                    startingCamera = false
                    updateShutter()
                }
            }, ContextCompat.getMainExecutor(this))
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    @SuppressLint("MissingPermission") // startCamera is entered only after a permission check or grant.
    private fun bindCamera(provider: ProcessCameraProvider) {
        val viewport = checkNotNull(previewView.viewPort)
        val selector = if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
            CameraSelector.DEFAULT_BACK_CAMERA
        } else {
            CameraSelector.DEFAULT_FRONT_CAMERA
        }
        val imageAnalysis = ImageAnalysis.Builder()
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .setTargetRotation(viewport.rotation)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()

        fun createPreview(highDetail: Boolean): Preview = Preview.Builder()
            .setTargetRotation(viewport.rotation)
            .apply {
                Camera2Interop.Extender(this).setSessionCaptureCallback(focusResults)
                if (highDetail) {
                    setResolutionSelector(ResolutionSelector.Builder()
                        .setResolutionStrategy(ResolutionStrategy(
                            Size(1920, 1440),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER,
                        ))
                        .build())
                }
            }
            .build()
            .also { it.surfaceProvider = previewView.surfaceProvider }

        var steady = canSteady

        fun tryUseCases(preview: Preview, capture: UseCase?, analyzeDepth: Boolean): Camera? {
            val group = UseCaseGroup.Builder().setViewPort(viewport).addUseCase(preview)
            if (steady) {
                val view = steadyView ?: SteadyView(::stopSteadying).also { steadyView = it }
                group.addEffect(SteadyEffect(view, capture is VideoCapture<*>, ::stopSteadying))
            } else {
                steadyView?.release()
                steadyView = null
            }
            if (analyzeDepth) group.addUseCase(imageAnalysis)
            if (capture != null) group.addUseCase(capture)
            return try {
                provider.bindToLifecycle(this, selector, group.build()).also {
                    previewUseCase = preview
                    analysis = imageAnalysis.takeIf { analyzeDepth }
                }
            } catch (error: IllegalArgumentException) {
                Log.d("AcuityCamera", "Camera stream combination unavailable", error)
                provider.unbind(*listOfNotNull(preview, capture, imageAnalysis).toTypedArray())
                null
            }
        }

        fun tryPhoto(highDetailPreview: Boolean, highDetailStill: Boolean, analyzeDepth: Boolean = true): Camera? {
            val preview = createPreview(highDetailPreview)
            val capture = ImageCapture.Builder()
                .setTargetRotation(viewport.rotation)
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .apply {
                    if (highDetailStill) {
                        setResolutionSelector(ResolutionSelector.Builder()
                            .setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                            .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                            .build())
                    }
                }
                .build()
            return tryUseCases(preview, capture, analyzeDepth)?.also {
                photoCapture = capture
                Log.d(
                    "AcuityCamera",
                    "Preview stream ${preview.resolutionInfo?.resolution}, photo stream ${capture.resolutionInfo?.resolution}",
                )
            }
        }

        fun tryVideo(): Camera? {
            val info = selector.filter(provider.availableCameraInfos).firstOrNull() ?: return null
            val qualities = Recorder.getVideoCapabilities(info).getSupportedQualities(DynamicRange.SDR)
            for (analyzeDepth in listOf(true, false)) {
                for (quality in qualities.filter { !analyzeDepth || it != Quality.SD || qualities.size == 1 }) {
                    val recorder = Recorder.Builder().setQualitySelector(QualitySelector.from(quality)).build()
                    val capture = VideoCapture.Builder(recorder)
                        .setTargetRotation(viewport.rotation)
                        .setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
                        .build()
                    val camera = tryUseCases(createPreview(highDetail = false), capture, analyzeDepth)
                    if (camera != null) {
                        videoCapture = capture
                        Log.d("AcuityCamera", "Video quality $quality, analysis=$analyzeDepth")
                        return camera
                    }
                }
            }
            return null
        }

        val requested = if (videoMode) {
            tryVideo() ?: run {
                // A plain recording is better than none.
                steady = false
                tryVideo()
            }
        } else {
            tryPhoto(highDetailPreview = true, highDetailStill = true)
                ?: tryPhoto(highDetailPreview = false, highDetailStill = true)
                ?: tryPhoto(highDetailPreview = false, highDetailStill = false)
                ?: tryPhoto(highDetailPreview = false, highDetailStill = true, analyzeDepth = false)
                ?: tryPhoto(highDetailPreview = false, highDetailStill = false, analyzeDepth = false)
        }
        val camera = requested ?: checkNotNull(
            tryUseCases(createPreview(highDetail = false), null, analyzeDepth = true)
                ?: tryUseCases(createPreview(highDetail = false), null, analyzeDepth = false),
        ).also {
            showCameraMessage(if (videoMode) R.string.video_unavailable else R.string.photo_unavailable)
        }
        frontCamera = selector == CameraSelector.DEFAULT_FRONT_CAMERA
        focusOverlay.bind(previewView, camera)
        this.camera = camera
        lens = getSystemService(CameraManager::class.java)
            .getCameraCharacteristics(Camera2CameraInfo.from(camera.cameraInfo).cameraId)
        // While recording, CameraX hands over the picture as the sensor sees it.
        val turn = if (videoCapture == null) 0 else camera.cameraInfo.getSensorRotationDegrees(viewport.rotation)
        steadyView?.orientation = PhotoOrientation.entries.first {
            it.rotation == turn.toFloat() && it.mirrored == (videoCapture != null && frontCamera)
        }
        applySize()
        cameraProvider = provider
        val binding = Any()
        val mirrored = frontCamera
        focusOverlay.focusSize = { point ->
            liveDepth.meteringSize(binding, if (mirrored) 1f - point.x else point.x, point.y)
        }
        analysis?.setAnalyzer(
            analysisExecutor,
            AttentionAnalyzer(selectedPolicy::get) { frame -> liveDepth.offer(frame, binding) },
        )
        policyButton.visibility = if (analysis != null) View.VISIBLE else View.GONE
        depthButton.visibility = View.VISIBLE
        sizeSwitch.visibility = View.VISIBLE
        burstButton.visibility = if (Build.VERSION.SDK_INT >= 29 && BurstActivity.burstCamera(this) != null) {
            View.VISIBLE
        } else {
            View.GONE
        }
        modeButton.visibility = View.VISIBLE
        if (previewView.previewStreamState.value == PreviewView.StreamState.STREAMING) showViewfinderStatus()
        updateShutter()
    }

    /** Goes back to the plain viewfinder on phones where the steady one fails. */
    private fun stopSteadying(error: Throwable) = runOnUiThread {
        if (!canSteady) return@runOnUiThread
        Log.w("AcuityCamera", "Could not steady the viewfinder", error)
        canSteady = false
        val failed = steadyView
        steadyView = null
        if (!isDestroyed && previewUseCase != null) {
            releaseCamera()
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) startCamera()
        }
        failed?.release()
    }

    private fun openCameraScreen(screen: Intent) {
        if (savingPhoto || startingVideo || recording != null || finishingVideo || previewUseCase == null) return
        releaseCamera()
        depthButton.visibility = View.GONE
        sizeSwitch.visibility = View.GONE
        burstButton.visibility = View.GONE
        modeButton.visibility = View.GONE
        updateShutter()
        openScreen.launch(screen)
    }

    private fun releaseCamera() {
        analysis?.clearAnalyzer()
        cameraProvider?.unbind(*listOfNotNull(previewUseCase, analysis, photoCapture, videoCapture).toTypedArray())
        previewUseCase = null
        camera = null
        lens = null
        subjectMm = null
        analysis = null
        photoCapture = null
        videoCapture = null
        focusOverlay.setStreaming(false)
        focusOverlay.focusSize = null
        steadyView?.anchor = PhotoPoint(0.5f, 0.5f)
    }

    private fun showViewfinderStatus() {
        status.setText(when {
            recording != null && !finishingVideo -> R.string.video_recording
            analysis == null -> R.string.camera_tap_without_depth
            else -> R.string.camera_tap_to_focus
        })
    }

    private fun updateShutter() {
        val busy = savingPhoto || startingVideo || recording != null || finishingVideo
        focusOverlay.capturePending = savingPhoto || startingVideo
        depthButton.isEnabled = !busy && !startingCamera
        sizeSwitch.isEnabled = depthButton.isEnabled
        burstButton.isEnabled = depthButton.isEnabled
        modeButton.isEnabled = !busy && !startingCamera
        modeButton.setText(if (videoMode) R.string.photo_mode else R.string.video_mode)
        findViewById<Button>(R.id.review_photo).isEnabled = !busy
        shutterButton.visibility = if (photoCapture != null || videoCapture != null) View.VISIBLE else View.GONE
        shutterButton.isEnabled = !savingPhoto && !startingVideo && !finishingVideo &&
            (recording != null || previewView.previewStreamState.value == PreviewView.StreamState.STREAMING)
        shutterButton.setText(when {
            savingPhoto -> R.string.photo_saving
            startingVideo -> R.string.video_starting
            finishingVideo -> R.string.video_saving
            recording != null -> R.string.video_stop
            videoMode -> R.string.video_record
            else -> R.string.photo_take
        })
    }

    private fun capturePreviewDetail(point: PhotoPoint) {
        val capture = photoCapture ?: return
        if (!shutterButton.isEnabled || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val directory = PhotoReviewActivity.detailDirectory(this)
        val file = try {
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not create detail cache")
            File.createTempFile("acuity-detail-", ".jpg", directory)
        } catch (error: IOException) {
            Log.w("AcuityCamera", "Could not create detail frame", error)
            showCameraMessage(R.string.detail_load_failed)
            return
        }
        val metadata = ImageCapture.Metadata().apply { isReversedHorizontal = frontCamera }
        val output = ImageCapture.OutputFileOptions.Builder(file).setMetadata(metadata).build()
        previewView.display?.let { capture.targetRotation = it.rotation }
        savingPhoto = true
        updateShutter()
        capture.takePicture(output, ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                if (isFinishing || isDestroyed) {
                    file.delete()
                    return
                }
                savingPhoto = false
                updateShutter()
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    startActivity(PhotoReviewActivity.previewDetail(this@MainActivity, file, point))
                } else {
                    file.delete()
                }
            }

            override fun onError(error: ImageCaptureException) {
                file.delete()
                Log.w("AcuityCamera", "Could not capture detail frame", error)
                finishPhotoSave(getString(R.string.detail_load_failed))
            }
        })
    }

    private fun useShutter() {
        if (!shutterButton.isEnabled) return
        if (recording != null) {
            stopVideo()
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestStorage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        if (videoMode) prepareVideo() else preparePhoto()
    }

    private fun preparePhoto() {
        val capture = photoCapture ?: return
        savingPhoto = true
        updateShutter()
        focusOverlay.afterFocus {
            if (isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                savingPhoto = false
                if (!isDestroyed) updateShutter()
            } else if (Build.VERSION.SDK_INT >= 29 && mergesPhotos()) {
                savingPhoto = false
                val zoom = (camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f) * (steadyView?.crop ?: 1f)
                openCameraScreen(BurstActivity.takePhoto(this, zoom, focusOverlay.focusPoint))
            } else {
                takePhoto(capture)
            }
        }
    }

    /** Life size shows more detail than one frame holds. Merged photos are upright only. */
    private fun mergesPhotos() = sizeSwitch.isChecked && burstButton.visibility == View.VISIBLE &&
        previewView.display?.rotation == Surface.ROTATION_0

    private fun takePhoto(capture: ImageCapture) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "AcuityFrame_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Acuity Frame")
            }
        }
        val output = ImageCapture.OutputFileOptions.Builder(
            contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            values,
        ).build()
        previewView.display?.let { capture.targetRotation = it.rotation }
        capture.takePicture(output, ContextCompat.getMainExecutor(this), object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                if (isDestroyed) return
                val uri = result.savedUri
                if (uri != null) lastPhoto = uri
                if (uri == null) {
                    finishPhotoSave(getString(R.string.photo_saved))
                } else {
                    showSavedDimensions(uri)
                }
            }

            override fun onError(error: ImageCaptureException) {
                Log.w("AcuityCamera", "Could not save photo", error)
                finishPhotoSave(getString(R.string.photo_failed))
            }
        })
    }

    private fun prepareVideo() {
        val capture = videoCapture ?: return
        startingVideo = true
        updateShutter()
        focusOverlay.afterFocus {
            startingVideo = false
            if (isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                if (!isDestroyed) updateShutter()
            } else {
                startVideo(capture)
            }
        }
    }

    private fun startVideo(capture: VideoCapture<Recorder>) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "AcuityFrame_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Acuity Frame")
            }
        }
        val output = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values)
            .build()
        previewView.display?.let { capture.targetRotation = it.rotation }
        try {
            recording = capture.output.prepareRecording(this, output)
                .start(ContextCompat.getMainExecutor(this)) { event ->
                    when (event) {
                        is VideoRecordEvent.Start -> if (!isDestroyed) showViewfinderStatus()
                        is VideoRecordEvent.Finalize -> finishVideo(event)
                    }
                }
        } catch (error: RuntimeException) {
            Log.w("AcuityCamera", "Could not start recording", error)
            showCameraMessage(R.string.video_failed)
        }
        updateShutter()
    }

    private fun stopVideo() {
        val active = recording ?: return
        if (finishingVideo) return
        finishingVideo = true
        active.stop()
        showViewfinderStatus()
        updateShutter()
    }

    private fun finishVideo(event: VideoRecordEvent.Finalize) {
        recording = null
        finishingVideo = false
        val saved = event.outputResults.outputUri != Uri.EMPTY &&
            event.recordingStats.recordedDurationNanos > 0 &&
            (event.error == VideoRecordEvent.Finalize.ERROR_NONE ||
                event.error == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE)
        if (!saved) Log.w("AcuityCamera", "Recording failed with error ${event.error}", event.cause)
        if (!isDestroyed) {
            showViewfinderStatus()
            updateShutter()
            showCameraMessage(if (saved) R.string.video_saved else R.string.video_failed)
        }
    }

    private fun showSavedDimensions(uri: Uri) {
        analysisExecutor.execute {
            val dimensions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            try {
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, dimensions) }
            } catch (error: Exception) {
                Log.d("AcuityCamera", "Could not read saved JPEG dimensions", error)
            }
            runOnUiThread {
                val message = if (dimensions.outWidth > 0 && dimensions.outHeight > 0) {
                    getString(R.string.photo_saved_dimensions, dimensions.outWidth, dimensions.outHeight)
                } else {
                    getString(R.string.photo_saved)
                }
                finishPhotoSave(message)
            }
        }
    }

    private fun finishPhotoSave(message: CharSequence) {
        if (isDestroyed) return
        savingPhoto = false
        updateShutter()
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showCameraMessage(message: Int) {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onStop() {
        stopVideo()
        focusOverlay.setStreaming(false)
        super.onStop()
    }

    override fun onDestroy() {
        updates.close()
        analysis?.clearAnalyzer()
        analysisExecutor.execute(liveDepth::close)
        analysisExecutor.shutdown()
        super.onDestroy()
        steadyView?.release()
    }
}

/** How much of a zoom the steady viewfinder does itself, which hides 4% of the picture on each side. */
private const val STEADY_CROP = 1.09f
