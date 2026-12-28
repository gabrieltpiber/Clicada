package com.camapp.probe

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraManager
import android.util.Size
import com.camapp.probe.render.NeutralRenderer.MAX_PIXELS
import com.camapp.probe.render.NeutralRenderer.MAX_SIDE
import com.camapp.probe.render.sensorAspectOf
import kotlin.math.abs

internal data class CameraProfile(
    val id: String,
    val info: C,
    val raw: Size?,
    val preview: Size,
    val report: String,
) {
    val orientation = requireNotNull(info[C.SENSOR_ORIENTATION])
    /**
     * The shape of what is captured, for [Aspect.ratio][com.camapp.probe.render.Aspect.ratio] and all that draws a
     * frame. It is that of [raw], as the photo is made of that and the [preview] may only come close to it. Without
     * RAW there are no photos, and the preview is all there is to go by.
     */
    val sensorAspect = (raw ?: preview).let { sensorAspectOf(it.width, it.height) }
    val exposureRange = info[C.CONTROL_AE_COMPENSATION_RANGE]?.let { it.lower..it.upper } ?: 0..0
    val exposureStep = info[C.CONTROL_AE_COMPENSATION_STEP]?.toFloat() ?: 0f

    /** Null if tapping the preview can't focus or meter. */
    val tap = info[C.SENSOR_INFO_ACTIVE_ARRAY_SIZE]?.let { array ->
        tapSupport(info[C.CONTROL_MAX_REGIONS_AF], info[C.CONTROL_AF_AVAILABLE_MODES],
            info[C.CONTROL_MAX_REGIONS_AE], array.width(), array.height())
    }

    /** Whether the lens focuses by itself. Otherwise there is nothing to stop. */
    val autofocus = info[C.CONTROL_AF_AVAILABLE_MODES]?.any {
        it != C.CONTROL_AF_MODE_OFF && it != C.CONTROL_AF_MODE_EDOF
    } == true
    val locksExposure = info[C.CONTROL_AE_LOCK_AVAILABLE] == true
}

internal fun CameraManager.probeRear(): CameraProfile {
    val report = StringBuilder()
    val cameras = cameraIdList.mapNotNull { id ->
        val info = getCameraCharacteristics(id)
        if (info[C.LENS_FACING] != C.LENS_FACING_BACK) return@mapNotNull null
        val map = info[C.SCALER_STREAM_CONFIGURATION_MAP] ?: return@mapNotNull null
        val caps = info[C.REQUEST_AVAILABLE_CAPABILITIES] ?: intArrayOf()
        val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR).orEmpty()
        val bayer = info[C.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT] in
            C.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB..C.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR
        val supportsRaw = C.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps
        val raw = if (!bayer || !supportsRaw) null else rawSizes.filter {
            it.width <= MAX_SIDE && it.height <= MAX_SIDE &&
                it.width.toLong() * it.height <= MAX_PIXELS
        }.minByOrNull { abs(it.width * it.height - 12_000_000) }
        val aspect = raw?.let { it.width.toDouble() / it.height } ?: 4.0 / 3
        val previews = map.getOutputSizes(SurfaceTexture::class.java).orEmpty()
        val preview = previews.filter { it.width <= 1920 && it.height <= 1080 }
            .minWithOrNull(compareBy<Size> { abs(it.width.toDouble() / it.height - aspect) }
                .thenByDescending { it.width }) ?: return@mapNotNull null
        report.appendLine("Rear camera $id   ·   ${info[C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.joinToString()} mm")
        report.appendLine("RAW  $supportsRaw   ·   Bayer  $bayer")
        report.appendLine("Manual sensor  ${C.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps}")
        report.appendLine("EV steps  ${info[C.CONTROL_AE_COMPENSATION_RANGE]} × ${info[C.CONTROL_AE_COMPENSATION_STEP]}")
        report.appendLine("AF / AE regions  ${info[C.CONTROL_MAX_REGIONS_AF]} / ${info[C.CONTROL_MAX_REGIONS_AE]}")
        report.appendLine("Physical IDs  ${info.physicalCameraIds.joinToString().ifBlank { "—" }}")
        report.appendLine("Preview  $preview   ·   Sensor  ${info[C.SENSOR_ORIENTATION]}°")
        for (size in rawSizes) {
            val stall = map.getOutputStallDuration(ImageFormat.RAW_SENSOR, size)
            val duration = map.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, size)
            report.appendLine("$size   ·   min ${duration / 1_000_000} ms   ·   stall ${stall / 1_000_000} ms")
        }
        report.appendLine()
        CameraProfile(id, info, raw, preview, "")
    }
    val camera = cameras.firstOrNull { it.raw != null } ?: cameras.firstOrNull()
        ?: error("No rear camera with a compatible preview.")
    return camera.copy(report = report.toString().trim())
}
