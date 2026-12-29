package com.acuityframe.app.camera

import kotlin.math.PI
import kotlin.math.tan

/**
 * The zoom at which things on the screen look as large as they do past its edge, for eyes [eyesMm] from the screen.
 * [shownPixelsPerDegree] describes the unzoomed preview on this screen.
 */
internal fun lifeSizeZoom(shownPixelsPerDegree: Double, screenPixelsPerMm: Double, eyesMm: Int): Double {
    val wanted = screenPixelsPerMm * eyesMm * tan(PI / 180)
    // The camera is nearer to the scene than the eyes, so it already sees things larger.
    val nearer = (SUBJECT_MM - eyesMm) / SUBJECT_MM
    return wanted / shownPixelsPerDegree * nearer
}

// shortcut: assumes things are 1.5 m from the eyes, use the measured focus distance once phones prove accurate.
private const val SUBJECT_MM = 1500.0
