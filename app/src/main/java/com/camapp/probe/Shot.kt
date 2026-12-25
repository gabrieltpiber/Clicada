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

internal fun captureRotation(sensor: Int, device: Int) = (sensor + device) % 360

internal fun stableQuadrant(angle: Int, previous: Int): Int {
    if (angle < 0) return previous
    val distance = (angle - previous + 360) % 360
    return if (distance in 55..305) ((angle + 45) / 90 * 90) % 360 else previous
}
