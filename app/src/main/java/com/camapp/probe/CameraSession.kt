package com.camapp.probe

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.util.concurrent.Executor
import java.util.concurrent.Executors

internal sealed interface CameraStatus {
    data object Opening : CameraStatus
    data object Streaming : CameraStatus
    data object Capturing : CameraStatus
    data object Writing : CameraStatus
    data class Error(val message: String) : CameraStatus
}

// A single ordered queue for all camera generations. Never block it with DNG encoding.
internal val cameraQueue = Handler(HandlerThread("CamApp-Camera").apply { start() }.looper)
private val writer = Executors.newSingleThreadExecutor()

/** Every method and hardware callback runs on cameraQueue. */
internal class CameraSession(
    private val manager: CameraManager,
    private val profile: CameraProfile,
    texture: SurfaceTexture,
    private val negatives: Negatives,
    private val status: (CameraStatus) -> Unit,
    private val message: (String) -> Unit,
) : AutoCloseable {
    private val executor = Executor { cameraQueue.post(it) }
    private val preview = Surface(texture.apply {
        setDefaultBufferSize(profile.preview.width, profile.preview.height)
    })
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var pending: Shot<Image, TotalCaptureResult>? = null
    private var writing = false
    private var compensation = 0
    private var closed = false
    private val timeout = Runnable { fail("Camera timed out. Try reopening it.") }
    private val alarm = object : Alarm {
        private var task: Runnable? = null

        override fun set(delayMillis: Long, action: () -> Unit) {
            cancel()
            task = Runnable { guarded { action() } }.also { cameraQueue.postDelayed(it, delayMillis) }
        }

        override fun cancel() {
            task?.let { cameraQueue.removeCallbacks(it) }
            task = null
        }
    }
    private val focus = TapFocus(alarm, ::aim)

    @SuppressLint("MissingPermission")
    fun open() = guarded {
        status(CameraStatus.Opening)
        cameraQueue.postDelayed(timeout, 10_000)
        manager.openCamera(profile.id, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if (closed) return device.close()
                camera = device
                guarded { configure(device) }
            }

            override fun onDisconnected(device: CameraDevice) {
                if (camera !== device) device.close()
                fail("Camera disconnected.")
            }

            override fun onError(device: CameraDevice, error: Int) {
                if (camera !== device) device.close()
                fail("Camera unavailable (error $error).")
            }
        }, cameraQueue)
    }

    private fun configure(device: CameraDevice) {
        val outputs = mutableListOf(OutputConfiguration(preview))
        profile.raw?.let { size ->
            val raw = ImageReader.newInstance(size.width, size.height, ImageFormat.RAW_SENSOR, 2)
            reader = raw
            raw.setOnImageAvailableListener({ source ->
                guarded {
                    val image = source.acquireNextImage() ?: return@guarded
                    pending?.image(image.timestamp, image) ?: image.close()
                }
            }, cameraQueue)
            outputs.add(OutputConfiguration(raw.surface))
        }
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(value: CameraCaptureSession) {
                if (closed) return value.close()
                guarded {
                    session = value
                    updatePreview()
                    cameraQueue.removeCallbacks(timeout)
                    status(CameraStatus.Streaming)
                }
            }

            override fun onConfigureFailed(value: CameraCaptureSession) {
                value.close()
                fail("Preview configuration failed on camera ${profile.id}.")
            }
        }
        device.createCaptureSession(SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR, outputs, executor, callback
        ))
    }

    fun setExposure(index: Int) = guarded {
        if (index == compensation) return@guarded
        compensation = index.coerceIn(profile.exposureRange)
        updatePreview()
        focus.hold()
    }

    /** Calls [onAimed] once the camera is aimed at [point]. A tap it can't follow now is ignored. */
    fun meter(point: SensorPoint, onAimed: () -> Unit) = guarded {
        if (session != null && profile.tap != null && focus.tap(point)) onAimed()
    }

    private fun updatePreview() {
        val stream = session ?: return
        val tap = profile.tap
        val point = focus.target
        val progress = if (tap == null || point == null) null else object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, data: TotalCaptureResult) = guarded {
                focus.frame(point, tap.settled(data[CaptureResult.CONTROL_AF_STATE], data[CaptureResult.CONTROL_AE_STATE]))
            }
        }
        stream.setRepeatingRequest(previewRequest(stream), progress, cameraQueue)
    }

    private fun previewRequest(
        stream: CameraCaptureSession,
        trigger: Int = CaptureRequest.CONTROL_AF_TRIGGER_IDLE,
    ) = stream.device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
        addTarget(preview)
        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, compensation)
        set(CaptureRequest.CONTROL_AF_TRIGGER, trigger)
        aimAtTarget()
    }.build()

    /** Without a target the template's own settings stay: continuous focus, and exposure for the whole frame. */
    private fun CaptureRequest.Builder.aimAtTarget() {
        val tap = profile.tap ?: return
        val point = focus.target ?: return
        val area = tap.area(point, profile.preview.width, profile.preview.height)
        val regions = arrayOf(MeteringRectangle(area.x, area.y, area.width, area.height, MeteringRectangle.METERING_WEIGHT_MAX))
        if (tap.focus) {
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            set(CaptureRequest.CONTROL_AF_REGIONS, regions)
        }
        if (tap.expose) set(CaptureRequest.CONTROL_AE_REGIONS, regions)
    }

    private fun aim() {
        // First, so that no frame in continuous focus follows the trigger and ends the scan.
        updatePreview()
        val stream = session ?: return
        val point = focus.target ?: return
        val focuses = profile.tap?.focus == true
        // A scan already under way ignores a new trigger until it is cancelled.
        if (focuses) stream.capture(previewRequest(stream, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL), null, cameraQueue)
        val trigger = if (focuses) CaptureRequest.CONTROL_AF_TRIGGER_START else CaptureRequest.CONTROL_AF_TRIGGER_IDLE
        stream.capture(previewRequest(stream, trigger), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, data: TotalCaptureResult) =
                focus.started(point)
        }, cameraQueue)
    }

    /**
     * Takes one photo to be developed with [recipe], unless another is still under way. [saved] gets its
     * finished original, on a background thread and even if the session has closed by then.
     */
    fun shoot(quadrant: Int, recipe: Recipe, saved: (Negatives.Capture) -> Unit) = guarded {
        if (session == null || reader == null || focus.shooting || writing) return@guarded
        if (!negatives.hasRoom(requireNotNull(profile.raw))) {
            message("Not enough space to save a DNG.")
            return@guarded
        }
        val rotation = captureRotation(profile.orientation, quadrant)
        status(CameraStatus.Capturing)
        focus.shoot { capture(rotation, recipe, saved) }
    }

    private fun capture(rotation: Int, recipe: Recipe, saved: (Negatives.Capture) -> Unit) {
        val stream = checkNotNull(session)
        val target = checkNotNull(reader).surface
        val request = stream.device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(target)
            aimAtTarget()
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, compensation)
            set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            val modes = profile.info[CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES]
            if (modes?.contains(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON) == true) {
                set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            }
        }.build()
        val shot = Shot<Image, TotalCaptureResult>(
            { frame, result -> write(frame, result, rotation, recipe, saved) },
            { fail("The image and exposure timestamps did not match.") },
        )
        pending = shot
        cameraQueue.postDelayed(timeout, 8_000)
        stream.capture(request, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, data: TotalCaptureResult) {
                if (pending !== shot) return
                val time = data[CaptureResult.SENSOR_TIMESTAMP] ?: return fail("Missing sensor timestamp.")
                shot.result(time, data)
            }

            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                if (pending === shot) fail("Capture failed.")
            }

            override fun onCaptureBufferLost(s: CameraCaptureSession, r: CaptureRequest, surface: Surface, frameNumber: Long) {
                if (pending === shot) fail("Camera dropped a frame.")
            }
        }, cameraQueue)
    }

    private fun write(
        image: Image,
        result: TotalCaptureResult,
        rotation: Int,
        recipe: Recipe,
        saved: (Negatives.Capture) -> Unit,
    ) {
        cameraQueue.removeCallbacks(timeout)
        pending = null
        if (profile.raw?.width != image.width || profile.raw.height != image.height) {
            image.close()
            fail("RAW size changed. Reopen the camera.")
            return
        }
        writing = true
        status(CameraStatus.Writing)
        writer.execute {
            val outcome = runCatching {
                image.use { negatives.save(profile, result, it, rotation, recipe) }.also(saved)
            }
            cameraQueue.post {
                writing = false
                if (closed) {
                    closeParts({ reader?.close() })
                    return@post
                }
                val feedback = outcome.fold(
                    onSuccess = {
                        if (!it.noted) return@fold "Saved DNG, but its look may be lost. Check free storage."
                        listOfNotNull(
                            "Saved DNG",
                            result[CaptureResult.SENSOR_SENSITIVITY]?.let { "ISO $it" },
                            result[CaptureResult.SENSOR_EXPOSURE_TIME]?.let { "%.2f ms".format(it / 1e6) },
                        ).joinToString("   ·   ")
                    },
                    onFailure = { "Not saved. Check available storage and try again." },
                )
                message(feedback)
                status(CameraStatus.Streaming)
            }
        }
        focus.shot()
    }

    private inline fun guarded(action: () -> Unit) {
        if (closed) return
        try {
            action()
        } catch (error: Exception) {
            fail(error.message ?: "Camera unavailable.")
        }
    }

    private fun fail(message: String) {
        if (closed) return
        close()
        status(CameraStatus.Error(message))
    }

    override fun close() {
        if (closed) return
        closed = true
        cameraQueue.removeCallbacks(timeout)
        alarm.cancel()
        closeParts(
            { pending?.cancel() },
            { session?.close() },
            { camera?.close() },
            { if (!writing) reader?.close() },
            { preview.release() },
        )
        pending = null
    }

    /** A camera that is already gone can object, which must not keep the rest open. */
    private fun closeParts(vararg parts: () -> Unit) = closeAll(*parts) {
        Log.w("CamApp", "Part of the camera did not close cleanly.", it)
    }
}
