package com.acuityframe.app.update

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import com.acuityframe.app.R
import java.io.File
import java.util.concurrent.Executors

internal class UpdateController(private val activity: ComponentActivity) {
    private val client = ReleaseClient(activity.applicationContext)
    private val worker = Executors.newSingleThreadExecutor()
    private var lastCheck = -1L
    private var busy = false
    private var dialog: AlertDialog? = null
    private var awaitingPermission: File? = null

    private val installAccess = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val apk = awaitingPermission ?: return@registerForActivityResult
        awaitingPermission = null
        if (activity.packageManager.canRequestPackageInstalls()) {
            install(apk)
        } else {
            apk.delete()
            toast(R.string.update_install_permission)
        }
    }

    fun check(manual: Boolean = false) {
        if (busy || dialog?.isShowing == true || awaitingPermission != null) return
        val now = SystemClock.elapsedRealtime()
        if (!manual && lastCheck >= 0 && now - lastCheck < 15 * 60_000) return
        lastCheck = now
        run(manual, operation = client::latest) { release ->
            if (release == null) {
                if (manual) toast(R.string.update_current)
                return@run
            }
            dialog = AlertDialog.Builder(activity)
                .setTitle(R.string.update_available)
                .setMessage(R.string.update_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.update_download) { _, _ ->
                    toast(R.string.update_downloading)
                    run(visibleFailure = true, operation = { client.download(release) }, abandoned = { it.delete() }) {
                        install(it)
                    }
                }
                .show()
        }
    }

    private fun install(apk: File) {
        try {
            if (!activity.packageManager.canRequestPackageInstalls()) {
                awaitingPermission = apk
                installAccess.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")))
                return
            }
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updates", apk)
            activity.startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (error: RuntimeException) {
            awaitingPermission = null
            apk.delete()
            Log.w(TAG, "Could not open Android package installer", error)
            toast(R.string.update_failed)
        }
    }

    private fun <T> run(
        visibleFailure: Boolean,
        operation: () -> T,
        abandoned: (T) -> Unit = {},
        ready: (T) -> Unit,
    ) {
        busy = true
        worker.execute {
            val result = runCatching(operation)
            activity.runOnUiThread {
                busy = false
                if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && !activity.isFinishing) {
                    result.onSuccess(ready).onFailure { error ->
                        Log.w(TAG, "Update operation failed", error)
                        if (visibleFailure) toast(R.string.update_failed)
                    }
                } else {
                    result.onSuccess(abandoned)
                    lastCheck = -1L
                }
            }
        }
    }

    private fun toast(message: Int) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()

    fun close() {
        dialog?.dismiss()
        awaitingPermission?.delete()
        worker.shutdown()
    }

    private companion object {
        const val TAG = "AcuityUpdates"
    }
}
