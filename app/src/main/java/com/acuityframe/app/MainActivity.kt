package com.acuityframe.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.camera.view.TransformExperimental
import androidx.camera.view.transform.CoordinateTransform
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.lifecycle.Lifecycle
import com.acuityframe.app.camera.AttentionAnalyzer
import com.acuityframe.app.camera.AttentionOverlay
import java.util.concurrent.Executors

@OptIn(TransformExperimental::class)
class MainActivity : ComponentActivity() {
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private lateinit var previewView: PreviewView
    private lateinit var overlay: AttentionOverlay
    private lateinit var status: TextView
    private lateinit var permissionButton: Button
    private var analysis: ImageAnalysis? = null
    private var startingCamera = false
    private var permissionRequested = false

    private val requestPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera() else showPermission()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        previewView = findViewById(R.id.camera_preview)
        overlay = findViewById(R.id.attention_overlay)
        status = findViewById(R.id.camera_status)
        permissionButton = findViewById(R.id.camera_permission)
        previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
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
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            showPermission()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("cameraPermissionRequested", permissionRequested)
        super.onSaveInstanceState(outState)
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
        val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
        val imageAnalysis = ImageAnalysis.Builder()
            .setTargetRotation(viewport.rotation)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
        val group = UseCaseGroup.Builder().setViewPort(viewport).addUseCase(preview)
            .addUseCase(imageAnalysis).build()
        provider.bindToLifecycle(this, selector, group)
        analysis = imageAnalysis
        imageAnalysis.setAnalyzer(analysisExecutor, AttentionAnalyzer { frame ->
            runOnUiThread {
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) showFrame(frame)
            }
        })
        status.setText(R.string.camera_searching)
    }

    private fun showFrame(frame: AttentionAnalyzer.Frame) {
        val target = previewView.outputTransform ?: return
        val transform = CoordinateTransform(frame.transform, target)
        val faces = frame.faces.map { RectF(it).also(transform::mapRect) }
        val selected = frame.selected?.let { RectF(it).also(transform::mapRect) }
        overlay.update(faces, selected)
        status.setText(
            when {
                selected != null -> R.string.camera_inspecting
                faces.isNotEmpty() -> R.string.camera_tracking
                else -> R.string.camera_searching
            },
        )
    }

    override fun onStop() {
        overlay.update(emptyList(), null)
        super.onStop()
    }

    override fun onDestroy() {
        analysis?.clearAnalyzer()
        analysisExecutor.shutdown()
        super.onDestroy()
    }
}
