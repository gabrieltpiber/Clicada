package com.camapp.probe

import android.hardware.camera2.CameraMetadata as M
import kotlin.math.min
import kotlin.math.roundToInt

/** Part of the active pixel array, counted from its own first pixel as Camera2 regions are. */
internal data class MeteringArea(val x: Int, val y: Int, val width: Int, val height: Int)

/** What the camera can do at a tapped point, on an active pixel array of [width] × [height]. */
internal data class TapSupport(val focus: Boolean, val expose: Boolean, val width: Int, val height: Int) {
    /** The square around [point], kept whole inside what the preview shows. */
    fun area(point: SensorPoint, previewWidth: Int, previewHeight: Int): MeteringArea {
        // A preview of another shape than the array shows its largest centred part.
        val scale = min(width.toFloat() / previewWidth, height.toFloat() / previewHeight)
        val shownWidth = previewWidth * scale
        val shownHeight = previewHeight * scale
        val side = (min(shownWidth, shownHeight) * AREA_SHARE).roundToInt()
        val left = (width - shownWidth) / 2 + (point.x * shownWidth - side / 2f).coerceIn(0f, shownWidth - side)
        val top = (height - shownHeight) / 2 + (point.y * shownHeight - side / 2f).coerceIn(0f, shownHeight - side)
        return MeteringArea(left.roundToInt(), top.roundToInt(), side, side)
    }

    /** Whether a frame's autofocus and exposure states show nothing left to wait for. Failed focus counts too. */
    fun settled(afState: Int?, aeState: Int?): Boolean {
        val focused = !focus || lensHeld(afState)
        val exposed = !expose || aeState != M.CONTROL_AE_STATE_SEARCHING
        return focused && exposed
    }

    private companion object {
        /** Side of the metered square, as a share of the preview's short side. */
        const val AREA_SHARE = .15f
    }
}

/** Whether a frame's autofocus state says that a trigger has stopped the lens, in focus or not. */
internal fun lensHeld(afState: Int?): Boolean =
    afState == M.CONTROL_AF_STATE_FOCUSED_LOCKED || afState == M.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED

/** Null if the camera can neither focus nor meter at a point. */
internal fun tapSupport(afRegions: Int?, afModes: IntArray?, aeRegions: Int?, width: Int, height: Int): TapSupport? {
    val focus = (afRegions ?: 0) > 0 && afModes?.contains(M.CONTROL_AF_MODE_AUTO) == true
    val expose = (aeRegions ?: 0) > 0
    return if (focus || expose) TapSupport(focus, expose, width, height) else null
}
