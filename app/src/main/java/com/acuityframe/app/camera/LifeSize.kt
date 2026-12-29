package com.acuityframe.app.camera

import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.util.DisplayMetrics
import kotlin.math.PI
import kotlin.math.tan

/** Tells a camera screen whether to open at life size. */
internal const val LIFE_SIZE = "lifeSize"

/**
 * The zoom at which things [subjectMm] from the camera look as large on [screen] as they do past its edge.
 * [shownLength] is the length on the screen, in pixels, of the whole unzoomed picture's long side.
 */
internal fun lifeSizeZoom(camera: C, screen: DisplayMetrics, shownLength: Int, subjectMm: Double?): Float? {
    val focal = camera[C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.firstOrNull() ?: return null
    val sensor = camera[C.SENSOR_INFO_PHYSICAL_SIZE] ?: return null
    val pixelsPerMm = (screen.xdpi + screen.ydpi) / 2 / 25.4
    return lifeSizeZoom(pixelsPerDegree(focal, sensor.width, shownLength), pixelsPerMm, subjectMm ?: USUAL_SUBJECT_MM).toFloat()
}

/** [shownPixelsPerDegree] describes the unzoomed picture on a screen with [screenPixelsPerMm]. */
internal fun lifeSizeZoom(shownPixelsPerDegree: Double, screenPixelsPerMm: Double, subjectMm: Double): Double {
    val wanted = screenPixelsPerMm * EYES_MM * tan(PI / 180)
    // The camera is nearer to the subject than the eyes, so it already sees it larger.
    return wanted / shownPixelsPerDegree * subjectMm / (subjectMm + EYES_MM)
}

/** How far from the camera the lens is focused, or null while it is moving or when the phone cannot tell. */
internal fun focusedMm(camera: C, result: CaptureResult): Double? {
    val calibration = camera[C.LENS_INFO_FOCUS_DISTANCE_CALIBRATION]
    if (calibration == null || calibration == CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED) return null
    when (result[CaptureResult.CONTROL_AF_STATE]) {
        CameraMetadata.CONTROL_AF_STATE_PASSIVE_SCAN, CameraMetadata.CONTROL_AF_STATE_ACTIVE_SCAN -> return null
    }
    // Zero diopters means infinitely far.
    return result[CaptureResult.LENS_FOCUS_DISTANCE]?.let { 1000.0 / it.coerceAtLeast(0.01f) }
}

/** Focus wanders slightly, and following every step would make the picture pulse. */
internal fun isNewSize(wanted: Float, current: Float) = wanted / current !in 0.96f..1.04f

// shortcut: assumes the screen is a comfortable 35 cm from the eyes, measure it once the front camera can run too.
private const val EYES_MM = 350.0
private const val USUAL_SUBJECT_MM = 1150.0
