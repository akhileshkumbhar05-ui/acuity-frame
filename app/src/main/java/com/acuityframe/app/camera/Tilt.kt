package com.acuityframe.app.camera

import android.content.Context
import android.view.OrientationEventListener
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

/** Notices how the phone is held, because the screen stays upright while auto-rotate is off. */
internal class Tilt(context: Context) : OrientationEventListener(context), DefaultLifecycleObserver {
    override fun onStart(owner: LifecycleOwner) = enable()

    override fun onStop(owner: LifecycleOwner) = disable()

    override fun onOrientationChanged(orientation: Int) {
        // A phone facing straight down cannot tell, so it keeps the last turn it knew.
        if (orientation != ORIENTATION_UNKNOWN) turn = nearestTurn(orientation)
    }

    companion object {
        /** Degrees the phone is turned clockwise, in quarter turns. All screens share it. */
        @Volatile var turn = 0
            private set
    }
}

internal fun nearestTurn(degrees: Int) = (degrees + 45) / 90 * 90 % 360
