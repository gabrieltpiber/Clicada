package com.camapp.probe

/** One timer. Setting it again replaces what it was set for. */
internal interface Alarm {
    fun set(delayMillis: Long, action: () -> Unit)
    fun cancel()
}

/** One request for the lens to stop in continuous focus. See [TapFocus.awaitLens]. */
internal class LensStop {
    /** Whether the camera has taken it. Frames before that describe an earlier one. */
    var started = false
}

/**
 * Follows a tap until the camera settles on it, holds it for a while, then returns to continuous focus.
 * The lens has to stay still for a photo, so a photo waits for the camera to settle, and taps are ignored until it is delivered.
 * [aim] points the camera at [target], or lets it go when there is none. [lock] has it hold still or lets it move
 * again, whenever [steady] has changed. If the lens still has to come to a stop for that, [lock] says so with
 * [awaitLens], and a photo waits for that too.
 */
internal class TapFocus(
    private val alarm: Alarm,
    private val lock: () -> Unit = {},
    private val aim: () -> Unit,
) {
    var target: SensorPoint? = null
        private set
    private var settling = false
    private var started = false
    private var exposing = false
    private var waitingPhoto: (() -> Unit)? = null

    /** What a lock is waiting for, or null once the lens has stopped or if it didn't have to. */
    private var stop: LensStop? = null

    /** Whether the user keeps focus and exposure as they are. Until that ends, taps are ignored and [target] stays. */
    var locked = false
        private set

    /** Whether the camera is to hold still. A tap from just before the lock settles first. */
    val steady get() = locked && !settling

    /** From the shutter press until the camera has delivered the photo. */
    val shooting get() = exposing || waitingPhoto != null

    /** Whether the camera was aimed at [point]. */
    fun tap(point: SensorPoint): Boolean {
        if (shooting || locked) return false
        target = point
        settling = true
        started = false
        alarm.set(SETTLE_MILLIS, ::settle)
        aim()
        return true
    }

    /**
     * Locks focus and exposure where they are, or lets them go. A tap is then kept for the full time from now, and
     * a photo that waited for the lens is taken right away, as always in continuous focus.
     */
    fun setLocked(on: Boolean) {
        if (locked == on) return
        locked = on
        if (settling) return // Then there is nothing to hold yet, and settle() sees to the rest.
        stop = null
        alarm.cancel()
        lock()
        if (stop == null) proceed()
    }

    /**
     * For [lock] to call when it has the lens stop, which can take until continuous focus has found something. That
     * begins once the camera has [started] on the result, and ends with a frame in which the [lens] has stopped.
     */
    fun awaitLens(): LensStop = LensStop().also {
        stop = it
        alarm.set(SETTLE_MILLIS, ::stopped)
    }

    /** The camera has taken the request to start on [point]. Frames before it describe an earlier tap. */
    fun started(point: SensorPoint) {
        // By identity: tapping the same place twice makes two taps.
        if (point === target) started = true
    }

    /** The camera has taken the [request] to stop. Does nothing if that is no longer wanted. */
    fun started(request: LensStop) {
        request.started = true
    }

    /** A preview frame aimed at [point] arrived. */
    fun frame(point: SensorPoint, settled: Boolean) {
        if (point === target && settling && started && settled) settle()
    }

    /** A preview frame arrived, and tells whether the lens is [still] for as long as the camera isn't told otherwise. */
    fun lens(still: Boolean) {
        if (still && stop?.started == true) stopped()
    }

    fun shoot(photo: () -> Unit) {
        if (shooting) return
        if (settling || stop != null) waitingPhoto = photo else expose(photo)
    }

    /** Has a photo that still waits for the camera to settle taken right away. */
    fun hurry() {
        if (waitingPhoto != null && settling) settle()
        if (waitingPhoto != null) stopped() // Settling can have led to a lock.
    }

    /** The camera delivered the photo. */
    fun shot() {
        exposing = false
        hold()
    }

    /** Someone is still working on this shot, so keep the tap for the full time from now. */
    fun hold() {
        if (target == null || settling || shooting || locked) return
        alarm.set(HOLD_MILLIS) {
            target = null
            aim()
        }
    }

    private fun settle() {
        settling = false
        alarm.cancel()
        if (locked) lock()
        if (stop == null) proceed()
    }

    private fun stopped() {
        stop = null
        alarm.cancel()
        proceed()
    }

    /** Takes the photo that has waited for the camera, if any. */
    private fun proceed() {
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
        /** Longest wait for focus and exposure, and for the lens to stop. A photo is taken after it either way. */
        const val SETTLE_MILLIS = 2_000L
        const val HOLD_MILLIS = 5_000L
    }
}
