package com.acuityframe.app.depth

import android.Manifest
import android.content.pm.PackageManager
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.util.Log
import android.view.Surface
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.acuityframe.app.R
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException

class DepthLabActivity : ComponentActivity() {
    private lateinit var surface: GLSurfaceView
    private lateinit var reading: TextView
    private lateinit var reticle: View
    private var session: Session? = null
    @Volatile private var activeSession: Session? = null
    private var installRequested = false
    private var surfaceFailed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_depth_lab)
        surface = findViewById(R.id.depth_preview)
        reading = findViewById(R.id.depth_reading)
        reticle = findViewById(R.id.depth_reticle)
        findViewById<Button>(R.id.depth_back).setOnClickListener { finish() }
        installRequested = savedInstanceState?.getBoolean("depthInstallRequested") ?: false

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.depth_root)) { view, insets ->
            val safeArea = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom)
            insets
        }
        surface.setEGLContextClientVersion(2)
        surface.setPreserveEGLContextOnPause(true)
        surface.setRenderer(DepthRenderer(
            sessionSource = { activeSession },
            displayRotation = { surface.display?.rotation ?: Surface.ROTATION_0 },
            onReading = ::showReading,
            onError = {
                runOnUiThread {
                    surfaceFailed = true
                    stopDepth()
                    showUnavailable(R.string.depth_camera_failed)
                }
            },
        ))
    }

    override fun onResume() {
        super.onResume()
        if (surfaceFailed) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            showUnavailable(R.string.camera_permission_needed)
            return
        }

        try {
            val ready = session ?: createSession() ?: return
            ready.resume()
            activeSession = ready
            reticle.visibility = View.VISIBLE
            reading.setText(R.string.depth_move_phone)
            surface.onResume()
        } catch (error: UnavailableDeviceNotCompatibleException) {
            showUnavailable(R.string.depth_unsupported)
        } catch (error: UnavailableUserDeclinedInstallationException) {
            showUnavailable(R.string.depth_services_needed)
        } catch (error: Exception) {
            Log.w("AcuityDepth", "Could not start depth session", error)
            showUnavailable(R.string.depth_camera_failed)
        }
    }

    private fun createSession(): Session? {
        if (ArCoreApk.getInstance().requestInstall(this, !installRequested) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
            installRequested = true
            reading.setText(R.string.depth_services_needed)
            return null
        }

        val candidate = Session(this)
        try {
            if (!candidate.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
                candidate.close()
                showUnavailable(R.string.depth_unsupported)
                return null
            }
            candidate.configure(candidate.config.apply {
                depthMode = Config.DepthMode.AUTOMATIC
                focusMode = Config.FocusMode.AUTO
                lightEstimationMode = Config.LightEstimationMode.DISABLED
                planeFindingMode = Config.PlaneFindingMode.DISABLED
                updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
            })
            return candidate.also { session = it }
        } catch (error: Exception) {
            candidate.close()
            throw error
        }
    }

    private fun showReading(millimeters: Int?) {
        runOnUiThread {
            if (activeSession == null || isFinishing || isDestroyed) return@runOnUiThread
            val message = if (millimeters == null) {
                getString(R.string.depth_move_phone)
            } else {
                getString(R.string.depth_meters, millimeters / 1000.0)
            }
            if (reading.text != message) reading.text = message
        }
    }

    private fun showUnavailable(message: Int) {
        reticle.visibility = View.GONE
        reading.setText(message)
    }

    private fun stopDepth() {
        surface.onPause()
        activeSession?.pause()
        activeSession = null
    }

    override fun onPause() {
        stopDepth()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("depthInstallRequested", installRequested)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        session?.close()
        super.onDestroy()
    }
}
