package com.camapp.probe

/** One timer. Setting it again replaces what it was set for. */
internal interface Alarm {
    fun set(delayMillis: Long, action: () -> Unit)
    fun cancel()
}

/**
 * Follows a tap until the camera settles on it, holds it for a while, then returns to continuous focus.
 * The lens has to stay still for a photo, so a photo waits for the camera to settle, and taps are ignored until it is delivered.
 * [aim] points the camera at [target], or lets it go when there is none.
 */
internal class TapFocus(private val alarm: Alarm, private val aim: () -> Unit) {
    var target: SensorPoint? = null
        private set
    private var settling = false
    private var started = false
    private var exposing = false
    private var waitingPhoto: (() -> Unit)? = null

    /** From the shutter press until the camera has delivered the photo. */
    val shooting get() = exposing || waitingPhoto != null

    /** Whether the camera was aimed at [point]. */
    fun tap(point: SensorPoint): Boolean {
        if (shooting) return false
        target = point
        settling = true
        started = false
        alarm.set(SETTLE_MILLIS, ::settle)
        aim()
        return true
    }

    /** The camera has taken the request to start on [point]. Frames before it describe an earlier tap. */
    fun started(point: SensorPoint) {
        // By identity: tapping the same place twice makes two taps.
        if (point === target) started = true
    }

    /** A preview frame aimed at [point] arrived. */
    fun frame(point: SensorPoint, settled: Boolean) {
        if (point === target && settling && started && settled) settle()
    }

    fun shoot(photo: () -> Unit) {
        if (shooting) return
        if (settling) waitingPhoto = photo else expose(photo)
    }

    /** Has a photo that still waits for the camera to settle taken right away. */
    fun hurry() {
        if (waitingPhoto != null) settle()
    }

    /** The camera delivered the photo. */
    fun shot() {
        exposing = false
        hold()
    }

    /** Someone is still working on this shot, so keep the tap for the full time from now. */
    fun hold() {
        if (target == null || settling || shooting) return
        alarm.set(HOLD_MILLIS) {
            target = null
            aim()
        }
    }

    private fun settle() {
        settling = false
        val photo = waitingPhoto
        waitingPhoto = null
        if (photo != null) expose(photo) else hold()
    }

    private fun expose(photo: () -> Unit) {
        alarm.cancel()
        exposing = true
        photo()
    }

    companion object {
        /** Longest wait for focus and exposure. A photo is taken after it either way. */
        const val SETTLE_MILLIS = 2_000L
        const val HOLD_MILLIS = 5_000L
    }
}
