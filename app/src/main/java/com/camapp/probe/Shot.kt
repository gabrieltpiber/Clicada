package com.camapp.probe

/** Exactly one still request. The two Camera2 callbacks can arrive in either order. */
internal class Shot<I : AutoCloseable, R>(
    private val ready: (I, R) -> Unit,
    private val mismatch: () -> Unit,
) {
    private var image: I? = null
    private var result: R? = null
    private var timestamp: Long? = null
    private var finished = false

    fun image(time: Long, value: I) {
        if (finished || image != null) {
            value.close()
            return
        }
        image = value
        match(time)
    }

    fun result(time: Long, value: R) {
        if (finished) return
        result = value
        match(time)
    }

    private fun match(time: Long) {
        if (timestamp != null && timestamp != time) {
            cancel()
            mismatch()
            return
        }
        timestamp = time
        val frame = image ?: return
        val metadata = result ?: return
        image = null
        finished = true
        ready(frame, metadata)
    }

    fun cancel() {
        finished = true
        image?.close()
        image = null
    }
}

/**
 * Answers a press of the shutter. Only if this returns true is a photo taken, and [accept] was called for it.
 * A press while the camera isn't [ready] is ignored, and one without room for the photo goes to [refuse].
 */
internal fun acceptsShot(ready: Boolean, hasRoom: () -> Boolean, refuse: () -> Unit, accept: () -> Unit): Boolean {
    if (!ready) return false
    if (!hasRoom()) {
        refuse()
        return false
    }
    accept()
    return true
}

internal fun captureRotation(sensor: Int, device: Int) = (sensor + device) % 360

internal fun stableQuadrant(angle: Int, previous: Int): Int {
    if (angle < 0) return previous
    val distance = (angle - previous + 360) % 360
    return if (distance in 55..305) ((angle + 45) / 90 * 90) % 360 else previous
}
