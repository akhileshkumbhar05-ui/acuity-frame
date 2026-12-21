package com.acuityframe.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.util.Size
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.lifecycle.Lifecycle
import com.acuityframe.app.attention.LearnedAttentionPolicy
import com.acuityframe.app.attention.PolicyDocument
import com.acuityframe.app.camera.AttentionAnalyzer
import com.acuityframe.app.camera.FocusOverlay
import com.acuityframe.app.depth.DepthLabActivity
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
    private lateinit var policyButton: Button
    private lateinit var depthButton: Button
    private val selectedPolicy = AtomicReference<LearnedAttentionPolicy?>()
    private var policyDocument: String? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var previewUseCase: Preview? = null
    private var analysis: ImageAnalysis? = null
    private var photoCapture: ImageCapture? = null
    private var savingPhoto = false
    private var lastPhoto: Uri? = null
    private var frontCamera = false
    private var startingCamera = false
    private var permissionRequested = false

    private val requestPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else showPermission()
    }
    private val requestPhotoStorage = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) takePhoto() else showPhotoMessage(R.string.photo_storage_needed)
    }

    private val chooseReviewPhoto = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) startActivity(PhotoReviewActivity.savedPhoto(this, uri))
    }

    private val choosePolicyFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importPolicy(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        updates = UpdateController(this)
        setContentView(R.layout.activity_main)
        previewView = findViewById(R.id.camera_preview)
        focusOverlay = findViewById(R.id.focus_overlay)
        status = findViewById(R.id.camera_status)
        permissionButton = findViewById(R.id.camera_permission)
        shutterButton = findViewById(R.id.camera_shutter)
        shutterButton.setOnClickListener { takePhoto() }
        focusOverlay.onInspect = ::capturePreviewDetail
        lastPhoto = savedInstanceState?.getString("lastPhoto")?.let(Uri::parse)
        findViewById<Button>(R.id.review_photo).setOnClickListener {
            val uri = lastPhoto
            if (uri == null) chooseReviewPhoto.launch(arrayOf("image/jpeg"))
            else if (!savingPhoto) startActivity(PhotoReviewActivity.savedPhoto(this, uri))
        }
        depthButton = findViewById(R.id.open_depth_lab)
        depthButton.setOnClickListener { openDepthLab() }
        findViewById<Button>(R.id.check_updates).setOnClickListener { updates.check(manual = true) }
        policyButton = findViewById(R.id.camera_policy)
        policyButton.setOnClickListener { showPolicyChoices() }
        savedInstanceState?.getString("policyDocument")?.let { text ->
            applyPolicy(text, PolicyDocument.parse(text))
        }
        previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        previewView.previewStreamState.observe(this) { state ->
            val streaming = state == PreviewView.StreamState.STREAMING
            focusOverlay.setStreaming(streaming)
            if (streaming) status.setText(R.string.camera_tap_to_focus)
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
        super.onSaveInstanceState(outState)
    }

    private fun showPolicyChoices() {
        AlertDialog.Builder(this)
            .setTitle(R.string.policy_choose)
            .setItems(arrayOf(getString(R.string.policy_use_baseline), getString(R.string.policy_import))) { _, item ->
                if (item == 0) applyPolicy(null, null) else choosePolicyFile.launch(arrayOf("*/*"))
            }
            .show()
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
        if (startingCamera || analysis != null) return
        startingCamera = true
        permissionButton.visibility = View.GONE
        status.setText(R.string.camera_starting)
        previewView.doOnLayout {
            val future = ProcessCameraProvider.getInstance(this)
            future.addListener({
                if (isDestroyed || isFinishing) return@addListener
                try {
                    bindCamera(future.get())
                } catch (error: Exception) {
                    Log.w("AcuityCamera", "Could not start camera", error)
                    status.setText(R.string.camera_unavailable)
                } finally {
                    startingCamera = false
                }
            }, ContextCompat.getMainExecutor(this))
        }
    }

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

        fun tryCamera(highDetailPreview: Boolean, highDetailStill: Boolean): Camera? {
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
            val group = UseCaseGroup.Builder().setViewPort(viewport).addUseCase(preview)
                .addUseCase(imageAnalysis).addUseCase(capture).build()
            return try {
                provider.bindToLifecycle(this, selector, group).also {
                    photoCapture = capture
                    previewUseCase = preview
                    Log.d(
                        "AcuityCamera",
                        "Preview stream ${preview.resolutionInfo?.resolution}, photo stream ${capture.resolutionInfo?.resolution}",
                    )
                }
            } catch (error: IllegalArgumentException) {
                Log.d("AcuityCamera", "Camera stream combination unavailable", error)
                provider.unbind(preview, capture, imageAnalysis)
                null
            }
        }

        val camera = tryCamera(highDetailPreview = true, highDetailStill = true)
            ?: tryCamera(highDetailPreview = false, highDetailStill = true)
            ?: tryCamera(highDetailPreview = false, highDetailStill = false)
            ?: run {
                val preview = createPreview(highDetail = false)
                provider.bindToLifecycle(
                    this,
                    selector,
                    UseCaseGroup.Builder().setViewPort(viewport).addUseCase(preview).addUseCase(imageAnalysis).build(),
                ).also {
                    previewUseCase = preview
                    showPhotoMessage(R.string.photo_unavailable)
                }
            }
        frontCamera = selector == CameraSelector.DEFAULT_FRONT_CAMERA
        focusOverlay.bind(previewView, camera)
        cameraProvider = provider
        analysis = imageAnalysis
        imageAnalysis.setAnalyzer(analysisExecutor, AttentionAnalyzer(selectedPolicy::get))
        policyButton.visibility = View.VISIBLE
        depthButton.visibility = View.VISIBLE
        updateShutter()
    }

    private fun openDepthLab() {
        if (savingPhoto || analysis == null) return
        analysis?.clearAnalyzer()
        cameraProvider?.unbind(*listOfNotNull(previewUseCase, analysis, photoCapture).toTypedArray())
        previewUseCase = null
        analysis = null
        photoCapture = null
        focusOverlay.setStreaming(false)
        depthButton.visibility = View.GONE
        updateShutter()
        startActivity(Intent(this, DepthLabActivity::class.java))
    }

    private fun updateShutter() {
        depthButton.isEnabled = !savingPhoto
        findViewById<Button>(R.id.review_photo).isEnabled = !savingPhoto
        shutterButton.visibility = if (photoCapture == null) View.GONE else View.VISIBLE
        shutterButton.isEnabled = !savingPhoto &&
            previewView.previewStreamState.value == PreviewView.StreamState.STREAMING
        shutterButton.setText(if (savingPhoto) R.string.photo_saving else R.string.photo_take)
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
            showPhotoMessage(R.string.detail_load_failed)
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

    private fun takePhoto() {
        val capture = photoCapture ?: return
        if (!shutterButton.isEnabled) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPhotoStorage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }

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
        savingPhoto = true
        updateShutter()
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

    private fun showPhotoMessage(message: Int) {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onStop() {
        focusOverlay.setStreaming(false)
        super.onStop()
    }

    override fun onDestroy() {
        updates.close()
        analysis?.clearAnalyzer()
        analysisExecutor.shutdown()
        super.onDestroy()
    }
}
