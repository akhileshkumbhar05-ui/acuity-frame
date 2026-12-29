package com.acuityframe.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ActivityInfo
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
import android.text.format.DateUtils
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.RadioGroup
import android.widget.Switch
import android.widget.TextView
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
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.lifecycle.Lifecycle
import com.acuityframe.app.attention.LearnedAttentionPolicy
import com.acuityframe.app.attention.PolicyDocument
import com.acuityframe.app.burst.BurstActivity
import com.acuityframe.app.burst.lastMergeSteps
import com.acuityframe.app.camera.AttentionAnalyzer
import com.acuityframe.app.camera.FocusOverlay
import com.acuityframe.app.camera.LiveDepthEstimator
import com.acuityframe.app.camera.LiveDetail
import com.acuityframe.app.camera.FullSensorActivity
import com.acuityframe.app.camera.SteadyEffect
import com.acuityframe.app.camera.SteadyView
import com.acuityframe.app.camera.Tilt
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
    private lateinit var shutterButton: ImageButton
    private lateinit var reviewButton: ImageButton
    private lateinit var menuButton: View
    private lateinit var soundButton: View
    private lateinit var modeChoice: RadioGroup
    private lateinit var timer: TextView
    private lateinit var sizeSwitch: Switch
    private var canMergePhotos = false
    private val hideStatus = Runnable { status.animate().alpha(0f) }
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

    /** The last photo or video. */
    private var lastShot: Uri? = null
    private var frontCamera = false

    /** Holds the viewfinder and recordings still, or null while the plain one is used. */
    private var steadyView: SteadyView? = null
    private var takingPlainPhoto = false
    private val liveDetail by lazy { LiveDetail.read(assets.open("live-detail.bin").use { it.readBytes() }) }
    private var canSteady = true
    private var startingCamera = false
    private var permissionRequested = false

    private val requestPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else showPermission()
    }
    private val requestStorage = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) useShutter() else say(R.string.photo_storage_needed)
    }
    private val requestSound = registerForActivityResult(ActivityResultContracts.RequestPermission()) { updateShutter() }

    /** For a tap on the button, where being refused without a question means that only the settings can help. */
    private val requestSoundAgain = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) openAppSettings()
        updateShutter()
    }

    private val chooseReviewPhoto = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) startActivity(PhotoReviewActivity.savedPhoto(this, uri))
    }

    private val openScreen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.data?.let(::showLastShot)
    }

    private val choosePolicyFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importPolicy(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        updates = UpdateController(this)
        lifecycle.addObserver(Tilt(this))
        liveDepth = LiveDepthEstimator(this)
        setContentView(R.layout.activity_main)
        previewView = findViewById(R.id.camera_preview)
        focusOverlay = findViewById(R.id.focus_overlay)
        status = findViewById(R.id.camera_status)
        permissionButton = findViewById(R.id.camera_permission)
        shutterButton = findViewById(R.id.camera_shutter)
        shutterButton.setOnClickListener { useShutter() }
        videoMode = savedInstanceState?.getBoolean("videoMode") ?: false
        modeChoice = findViewById(R.id.camera_mode)
        modeChoice.check(if (videoMode) R.id.mode_video else R.id.mode_photo)
        modeChoice.setOnCheckedChangeListener { _, id -> chooseMode(video = id == R.id.mode_video) }
        timer = findViewById(R.id.camera_timer)
        soundButton = findViewById(R.id.camera_sound)
        soundButton.setOnClickListener {
            // Android only says so after the first refusal, when it still allows a second question.
            val canAsk = shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            (if (canAsk) requestSound else requestSoundAgain).launch(Manifest.permission.RECORD_AUDIO)
        }
        focusOverlay.onInspect = { point -> capturePreviewDetail(focusOverlay.inPicture(point)) }
        focusOverlay.inPicture = { point ->
            steadyView?.let {
                it.anchor = point
                it.inPicture(point)
            } ?: point
        }
        reviewButton = findViewById(R.id.review_photo)
        reviewButton.clipToOutline = true
        reviewButton.setOnClickListener { openLastShot() }
        savedInstanceState?.getString("lastShot")?.let { showLastShot(Uri.parse(it)) }
        menuButton = findViewById(R.id.camera_menu)
        menuButton.setOnClickListener { showMenu() }
        sizeSwitch = findViewById(R.id.camera_size)
        sizeSwitch.isChecked = getPreferences(MODE_PRIVATE).getBoolean(LIFE_SIZE, true)
        sizeSwitch.setOnCheckedChangeListener { _, on ->
            getPreferences(MODE_PRIVATE).edit().putBoolean(LIFE_SIZE, on).apply()
            applySize()
        }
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
                openAppSettings()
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
        outState.putString("lastShot", lastShot?.toString())
        outState.putBoolean("videoMode", videoMode)
        super.onSaveInstanceState(outState)
    }

    private fun chooseMode(video: Boolean) {
        if (video == videoMode) return
        videoMode = video
        releaseCamera()
        startCamera()
        // Ask only once. After a refusal, the button on the screen offers it again.
        if (video && !canRecordSound() && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            requestSound.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun canRecordSound() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun openAppSettings() =
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))

    private fun showMenu() {
        val choices = PopupMenu(this, menuButton)
        choices.inflate(R.menu.camera)
        val menu = choices.menu
        val build = PackageInfoCompat.getLongVersionCode(packageManager.getPackageInfo(packageName, 0))
        menu.findItem(R.id.check_updates).title = getString(R.string.update_check_build, build)
        menu.findItem(R.id.open_burst).isVisible = canMergePhotos && previewUseCase != null
        menu.findItem(R.id.open_depth_lab).isVisible = previewUseCase != null
        menu.findItem(R.id.camera_policy).isVisible = analysis != null
        menu.findItem(R.id.camera_policy)
            .setTitle(if (policyDocument == null) R.string.policy_baseline else R.string.policy_learned)
        choices.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.open_burst -> if (Build.VERSION.SDK_INT >= 29) openCameraScreen(BurstActivity.open(this, sizeSwitch.isChecked))
                R.id.open_depth_lab -> openCameraScreen(Intent(this, DepthLabActivity::class.java))
                R.id.camera_check -> checkCamera()
                R.id.camera_policy -> showPolicyChoices()
                R.id.check_updates -> updates.check(manual = true)
                else -> return@setOnMenuItemClickListener false
            }
            true
        }
        choices.show()
    }

    private fun openLastShot() {
        val uri = lastShot
        if (uri == null) {
            chooseReviewPhoto.launch(arrayOf("image/jpeg"))
        } else if (contentResolver.getType(uri)?.startsWith("video/") == true) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            } catch (error: ActivityNotFoundException) {
                Log.d("AcuityCamera", "Could not play video", error)
                say(R.string.video_open_failed)
            }
        } else {
            startActivity(PhotoReviewActivity.savedPhoto(this, uri))
        }
    }

    private fun showLastShot(uri: Uri) {
        lastShot = uri
        if (Build.VERSION.SDK_INT < 29) return
        val side = reviewButton.layoutParams.width
        analysisExecutor.execute {
            val picture = runCatching { contentResolver.loadThumbnail(uri, Size(2 * side, 2 * side), null) }
                .onFailure { Log.d("AcuityCamera", "Could not load thumbnail", it) }.getOrNull()
            runOnUiThread {
                if (isDestroyed || uri != lastShot) return@runOnUiThread
                reviewButton.scaleType = if (picture == null) ImageView.ScaleType.CENTER else ImageView.ScaleType.CENTER_CROP
                if (picture == null) reviewButton.setImageResource(R.drawable.ic_photo) else reviewButton.setImageBitmap(picture)
            }
        }
    }

    private fun checkCamera() {
        analysisExecutor.execute {
            val report = runCatching { cameraReport(this) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                report.onSuccess(::showCameraReport).onFailure { error ->
                    Log.w("AcuityCamera", "Could not read camera capabilities", error)
                    say(R.string.camera_unavailable)
                }
            }
        }
    }

    private fun showCameraReport(report: String) = showReport(
        R.string.camera_check,
        listOfNotNull(liveDetailTime(), lastMergeSteps?.let { getString(R.string.merge_steps, it) }, report).joinToString("\n"),
    ) {
        if (Build.VERSION.SDK_INT >= 29 && BurstActivity.burstCamera(this@MainActivity) != null) {
            setNeutralButton(R.string.full_sensor_test) { _, _ -> openCameraScreen(Intent(this@MainActivity, FullSensorActivity::class.java)) }
        }
    }

    private fun liveDetailTime(): String {
        val view = steadyView ?: return getString(R.string.live_detail_off)
        val time = view.detailMillis?.let { getString(R.string.live_detail_time, it) } ?: getString(R.string.live_detail_off)
        val pace = view.pace
        return "$time\n${getString(R.string.live_pace, pace.skipped, pace.frames, pace.afterSlow)}"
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
        val crop = if (steadyView == null || takingPlainPhoto) 1f else size.coerceIn(1f, STEADY_CROP)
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
        analysisExecutor.execute {
            try {
                val text = checkNotNull(contentResolver.openInputStream(uri)).use(PolicyDocument::read)
                val policy = PolicyDocument.parse(text)
                runOnUiThread {
                    if (!isDestroyed) applyPolicy(text, policy)
                }
            } catch (error: Exception) {
                Log.w("AcuityCamera", "Could not import attention policy", error)
                runOnUiThread {
                    if (!isDestroyed) say(R.string.policy_invalid)
                }
            }
        }
    }

    private fun applyPolicy(text: String?, policy: LearnedAttentionPolicy?) {
        policyDocument = text
        selectedPolicy.set(policy)
    }

    private fun showPermission() {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            say(R.string.camera_unavailable, stays = true)
            return
        }
        val needsSettings = permissionRequested && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        permissionButton.setText(if (needsSettings) R.string.camera_settings else R.string.camera_permission)
        showPermissionPanel(true)
    }

    private fun showPermissionPanel(show: Boolean) {
        findViewById<View>(R.id.camera_permission_panel).visibility = if (show) View.VISIBLE else View.GONE
        for (id in listOf(R.id.camera_controls, R.id.camera_mode)) {
            findViewById<View>(id).visibility = if (show) View.INVISIBLE else View.VISIBLE
        }
    }

    private fun startCamera() {
        if (startingCamera || previewUseCase != null) return
        startingCamera = true
        showPermissionPanel(false)
        say(R.string.camera_starting, stays = true)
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
                    say(R.string.camera_unavailable, stays = true)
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
                val view = steadyView ?: SteadyView(liveDetail, ::stopSteadying).also { steadyView = it }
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
                    val recorder = Recorder.Builder()
                        .setQualitySelector(QualitySelector.from(quality))
                        // Compression at the usual rate would remove the detail again.
                        .setTargetVideoEncodingBitRate(if (quality == Quality.UHD) 50_000_000 else 20_000_000)
                        .build()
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
            say(if (videoMode) R.string.video_unavailable else R.string.photo_unavailable)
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
        sizeSwitch.visibility = View.VISIBLE
        canMergePhotos = Build.VERSION.SDK_INT >= 29 && BurstActivity.burstCamera(this) != null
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

    /** Shows a message over the picture. Unless it [stays], it fades so that it does not cover the view. */
    private fun say(message: CharSequence, stays: Boolean = false) {
        status.removeCallbacks(hideStatus)
        status.animate().cancel()
        status.alpha = 1f
        status.text = message
        if (!stays) status.postDelayed(hideStatus, 4000L)
    }

    private fun say(message: Int, stays: Boolean = false) = say(getString(message), stays)

    private fun showViewfinderStatus() = say(when {
        recording == null || finishingVideo -> R.string.camera_tap_to_focus
        canRecordSound() -> R.string.video_recording
        else -> R.string.video_recording_silent
    })

    private fun updateShutter() {
        val waiting = when {
            savingPhoto -> R.string.burst_hold_still
            startingVideo -> R.string.video_starting
            finishingVideo -> R.string.video_saving
            else -> null
        }
        val busyRing = findViewById<View>(R.id.camera_busy)
        val waited = busyRing.visibility == View.VISIBLE
        busyRing.visibility = if (waiting == null) View.GONE else View.VISIBLE
        if (waiting != null) say(waiting, stays = true) else if (waited) hideStatus.run()

        val isRecording = recording != null && !finishingVideo
        val busy = waiting != null || isRecording
        focusOverlay.capturePending = savingPhoto || startingVideo
        // Recording leaves only what is useful then, and turning the phone must not restart this screen and end it.
        findViewById<View>(R.id.camera_top).visibility = if (isRecording) View.INVISIBLE else View.VISIBLE
        for (view in listOf(modeChoice, reviewButton)) view.alpha = if (isRecording) 0f else 1f
        timer.visibility = if (isRecording) View.VISIBLE else View.GONE
        previewView.keepScreenOn = isRecording
        requestedOrientation = if (recording != null || startingVideo) {
            ActivityInfo.SCREEN_ORIENTATION_LOCKED
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }

        sizeSwitch.isEnabled = !busy && !startingCamera
        menuButton.isEnabled = !busy
        soundButton.isEnabled = !busy
        soundButton.visibility = if (videoMode && !canRecordSound()) View.VISIBLE else View.GONE
        for (i in 0 until modeChoice.childCount) modeChoice.getChildAt(i).isEnabled = !busy && !startingCamera
        reviewButton.isEnabled = !busy
        shutterButton.isEnabled = waiting == null && (photoCapture != null || videoCapture != null) &&
            (recording != null || previewView.previewStreamState.value == PreviewView.StreamState.STREAMING)
        shutterButton.isActivated = videoMode
        shutterButton.isSelected = isRecording
        shutterButton.contentDescription = getString(when {
            isRecording -> R.string.video_stop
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
            say(R.string.detail_load_failed)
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
                openCameraScreen(BurstActivity.takePhoto(this, sizeSwitch.isChecked, zoom, focusOverlay.focusPoint))
            } else {
                takePhoto(capture)
            }
        }
    }

    /** Life size shows more detail than one frame holds, and so does a tapped subject seen up close. */
    private fun mergesPhotos() = (sizeSwitch.isChecked || focusOverlay.focusPoint != null) && canMergePhotos &&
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
        // With auto-rotate off, the screen stays upright while the phone is held sideways.
        val screen = previewView.display?.rotation ?: Surface.ROTATION_0
        capture.targetRotation = if (screen != Surface.ROTATION_0) screen else when (Tilt.turn) {
            90 -> Surface.ROTATION_270
            180 -> Surface.ROTATION_180
            270 -> Surface.ROTATION_90
            else -> Surface.ROTATION_0
        }
        val saved = object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                if (isDestroyed) return
                val uri = result.savedUri
                if (uri != null) showLastShot(uri)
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
        }
        val executor = ContextCompat.getMainExecutor(this)
        val view = steadyView
        val camera = camera
        if (view == null || camera == null) return capture.takePicture(output, executor, saved)
        // The photo has to show what the screen shows, so the camera does all of the zoom for it.
        val zoom = (camera.cameraInfo.zoomState.value?.zoomRatio ?: 1f) * view.crop
        takingPlainPhoto = true
        view.crop = 1f
        camera.cameraControl.setZoomRatio(zoom).addListener({ capture.takePicture(output, executor, saved) }, executor)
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

    @SuppressLint("MissingPermission") // canRecordSound checks it.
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
            val pending = capture.output.prepareRecording(this, output)
            if (canRecordSound()) pending.withAudioEnabled()
            recording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
                showRecordedTime(event.recordingStats.recordedDurationNanos)
                when (event) {
                    is VideoRecordEvent.Start -> if (!isDestroyed) showViewfinderStatus()
                    is VideoRecordEvent.Finalize -> finishVideo(event)
                }
            }
            showRecordedTime(0)
            updateShutter()
        } catch (error: RuntimeException) {
            Log.w("AcuityCamera", "Could not start recording", error)
            updateShutter()
            say(R.string.video_failed)
        }
    }

    private fun showRecordedTime(nanos: Long) {
        timer.text = DateUtils.formatElapsedTime(nanos / 1_000_000_000)
    }

    private fun stopVideo() {
        val active = recording ?: return
        if (finishingVideo) return
        finishingVideo = true
        active.stop()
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
            updateShutter()
            if (saved) showLastShot(event.outputResults.outputUri)
            say(when {
                !saved -> R.string.video_failed
                event.recordingStats.audioStats.hasError() -> R.string.video_saved_silent
                else -> R.string.video_saved
            })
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
        if (takingPlainPhoto) {
            takingPlainPhoto = false
            applySize()
        }
        updateShutter()
        say(message)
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

/** How much of a zoom the steady viewfinder does itself, which hides 12% of the picture on each side. */
private const val STEADY_CROP = 1.33f

private const val LIFE_SIZE = "lifeSize"
