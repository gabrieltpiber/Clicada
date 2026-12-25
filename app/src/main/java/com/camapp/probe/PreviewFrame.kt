package com.camapp.probe

import kotlin.math.min

/** A point on the preview buffer as the sensor reads it out: (0, 0) is its first pixel, (1, 1) its last. */
internal data class SensorPoint(val x: Float, val y: Float)

/** How the preview buffer sits in the view: turned upright, scaled to fit and centred, with bars around it. */
internal class PreviewFrame(
    private val viewWidth: Int,
    private val viewHeight: Int,
    bufferWidth: Int,
    bufferHeight: Int,
    sensorOrientation: Int,
    displayRotation: Int,
) {
    /** Degrees clockwise from the sensor to the view. */
    private val turn = (sensorOrientation - displayRotation + 360) % 360
    private val sideways = turn % 180 != 0
    private val scale = min(
        viewWidth.toFloat() / if (sideways) bufferHeight else bufferWidth,
        viewHeight.toFloat() / if (sideways) bufferWidth else bufferHeight,
    )

    /** Size of the picture in the view. */
    val width = scale * if (sideways) bufferHeight else bufferWidth
    val height = scale * if (sideways) bufferWidth else bufferHeight

    /** Null on the bars. */
    fun sensorPoint(viewX: Float, viewY: Float): SensorPoint? {
        val x = (viewX - viewWidth / 2f) / width + .5f
        val y = (viewY - viewHeight / 2f) / height + .5f
        if (x !in 0f..1f || y !in 0f..1f) return null
        return when (turn) {
            90 -> SensorPoint(y, 1 - x)
            180 -> SensorPoint(1 - x, 1 - y)
            270 -> SensorPoint(1 - y, x)
            else -> SensorPoint(x, y)
        }
    }
}
