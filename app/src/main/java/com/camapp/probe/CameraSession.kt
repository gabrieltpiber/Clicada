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
import android.os.SystemClock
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

/** How the camera exposes the preview right now. Not every camera tells its [aperture]. */
internal data class ExposureReading(val nanos: Long, val iso: Int, val aperture: Float?)

/** Null unless the frame tells both, which cameras don't have to. */
private fun TotalCaptureResult.reading(): ExposureReading? {
    val nanos = get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return null
    val gain = get(CaptureResult.SENSOR_SENSITIVITY) ?: return null
    val boost = get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
    return ExposureReading(nanos, gain * boost / 100, get(CaptureResult.LENS_APERTURE))
}

/** The preview has a new reading with every frame, which is more than anyone can read. */
private const val READING_MILLIS = 250L

// A single ordered queue for all camera generations. Never block it with DNG encoding.
internal val cameraQueue = Handler(HandlerThread("Clicada-Camera").apply { start() }.looper)
private val writer = Executors.newSingleThreadExecutor()

/**
 * A photo that the user has asked for, until it is being written. It either reaches [saved] or [failed], and
 * neither needs the session or its screen.
 */
private class Order(
    val rotation: Int,
    val recipe: Recipe,
    val saved: (Negatives.Capture) -> Unit,
    val failed: (CaptureProblem) -> Unit,
)

/** Every method and hardware callback runs on cameraQueue. [refusal] gets the reason why a photo isn't taken. */
internal class CameraSession(
    private val manager: CameraManager,
    private val profile: CameraProfile,
    texture: SurfaceTexture,
    private val negatives: Negatives,
    private val status: (CameraStatus) -> Unit,
    private val reading: (ExposureReading) -> Unit,
    private val refusal: (String) -> Unit,
) : AutoCloseable {
    private val executor = Executor { cameraQueue.post(it) }
    private val preview = Surface(texture.apply {
        setDefaultBufferSize(profile.preview.width, profile.preview.height)
    })
    private val opening = CameraOpening()
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var order: Order? = null
    private var pending: Shot<Image, TotalCaptureResult>? = null
    private var writing = false
    private var compensation = 0
    private var nextReading = 0L
    private var closed = false
    private var onRetired: (() -> Unit)? = null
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
    private val focus = TapFocus(alarm, ::lock, ::aim)

    @SuppressLint("MissingPermission")
    fun open() = guarded {
        status(CameraStatus.Opening)
        cameraQueue.postDelayed(timeout, 10_000)
        opening.begin()
        manager.openCamera(profile.id, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                if (closed) return device.close()
                if (!opening.settle { closeParts({ device.close() }) }) return
                camera = device
                guarded { configure(device) }
            }

            override fun onDisconnected(device: CameraDevice) {
                if (camera !== device) closeParts({ device.close() })
                fail("Camera disconnected.")
            }

            override fun onError(device: CameraDevice, error: Int) {
                if (camera !== device) closeParts({ device.close() })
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

    /**
     * Keeps focus and exposure as they are until this is called again, also through photos. Taps are ignored
     * meanwhile, but [setExposure] still works. A camera that can't lock its exposure only keeps the focus.
     */
    fun setLocked(locked: Boolean) = guarded { if (session != null) focus.setLocked(locked) }

    private fun updatePreview() {
        val stream = session ?: return
        val tap = profile.tap
        val point = focus.target
        val progress = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, data: TotalCaptureResult) = guarded {
                report(data)
                val lens = data[CaptureResult.CONTROL_AF_STATE]
                if (tap != null && point != null) {
                    focus.frame(point, tap.settled(lens, data[CaptureResult.CONTROL_AE_STATE]))
                }
                focus.lens(lensHeld(lens))
            }
        }
        stream.setRepeatingRequest(previewRequest(stream), progress, cameraQueue)
    }

    private fun report(data: TotalCaptureResult) {
        val now = SystemClock.uptimeMillis()
        if (now < nextReading) return
        nextReading = now + READING_MILLIS
        data.reading()?.let(reading)
    }

    private fun previewRequest(
        stream: CameraCaptureSession,
        trigger: Int = CaptureRequest.CONTROL_AF_TRIGGER_IDLE,
    ) = stream.device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
        addTarget(preview)
        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, compensation)
        set(CaptureRequest.CONTROL_AF_TRIGGER, trigger)
        aimAtTarget()
        lockExposure()
    }.build()

    /** Compensation still applies to a locked exposure. */
    private fun CaptureRequest.Builder.lockExposure() {
        if (profile.locksExposure) set(CaptureRequest.CONTROL_AE_LOCK, focus.steady)
    }

    private fun lock() {
        updatePreview()
        val stream = session ?: return
        // After a tap to focus, the lens already stays where it is. A tap that only meters leaves it in continuous
        // focus, which stops at a trigger, until that is cancelled.
        val stopped = focus.target != null && profile.tap?.focus == true
        if (stopped || !profile.autofocus) return
        if (!focus.steady) {
            stream.capture(previewRequest(stream, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL), null, cameraQueue)
            return
        }
        // It first finishes a scan that is under way.
        val stop = focus.awaitLens()
        stream.capture(previewRequest(stream, CaptureRequest.CONTROL_AF_TRIGGER_START), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, data: TotalCaptureResult) =
                focus.started(stop)
        }, cameraQueue)
    }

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
     * Takes one photo to be developed with [recipe], unless another is still under way or there is no room for
     * it, which goes to [refusal]. [accepted] is called at once if it does take one, before anything can go wrong
     * with it. Then [saved] gets its finished original, or [failed] the reason why there is none. Either can come
     * on a background thread, and even after the session has closed.
     */
    fun shoot(
        quadrant: Int,
        recipe: Recipe,
        accepted: () -> Unit,
        saved: (Negatives.Capture) -> Unit,
        failed: (CaptureProblem) -> Unit,
    ) = guarded {
        val taken = acceptsShot(
            ready = session != null && reader != null && !focus.shooting && !writing,
            hasRoom = { negatives.hasRoom(requireNotNull(profile.raw)) },
            refuse = { refusal(LOW_STORAGE) },
            accept = accepted,
        )
        if (!taken) return@guarded
        val photo = Order(captureRotation(profile.orientation, quadrant), recipe, saved, failed)
        order = photo
        status(CameraStatus.Capturing)
        focus.shoot { capture(photo) }
    }

    private fun capture(photo: Order) {
        val stream = checkNotNull(session)
        val target = checkNotNull(reader).surface
        val request = stream.device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(target)
            aimAtTarget()
            lockExposure()
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, compensation)
            set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            val modes = profile.info[CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES]
            if (modes?.contains(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON) == true) {
                set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            }
        }.build()
        val shot = Shot<Image, TotalCaptureResult>(
            { frame, result -> write(frame, result, photo) },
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

    private fun write(image: Image, result: TotalCaptureResult, photo: Order) {
        cameraQueue.removeCallbacks(timeout)
        pending = null
        if (profile.raw?.width != image.width || profile.raw.height != image.height) {
            image.close()
            fail("RAW size changed. Reopen the camera.")
            return
        }
        order = null
        writing = true
        status(CameraStatus.Writing)
        writer.execute {
            runCatching {
                image.use { negatives.save(profile, result, it, photo.rotation, photo.recipe) }.also(photo.saved)
            }.onFailure {
                Log.w("Clicada", "A photo couldn't be saved.", it)
                photo.failed(CaptureProblem.NotSaved) // Here, as the session may be closed by now.
            }
            cameraQueue.post {
                writing = false
                if (closed) {
                    closeParts({ reader?.close() })
                    return@post
                }
                status(CameraStatus.Streaming)
            }
        }
        focus.shot()
        if (onRetired != null) close() // Nothing else needs the camera any more.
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
        if (!opening.settle()) return // That has closed it, and nobody looks at its status any more.
        close()
        status(CameraStatus.Error(message))
    }

    /**
     * Closes this once a camera that is still opening or a photo that is under way has arrived, or else at once,
     * and then calls [done]. That doesn't take longer than the timeout of either. Nobody sees the preview any
     * more, so it stops.
     */
    fun retire(done: () -> Unit) {
        if (closed) return done()
        onRetired = done
        if (order == null) return opening.abandon(::close)
        guarded { focus.hurry() }
        if (!closed) closeParts({ session?.stopRepeating() })
    }

    /** Gives up a photo that is still under way, and says so. */
    override fun close() {
        if (closed) return
        closed = true
        cameraQueue.removeCallbacks(timeout)
        alarm.cancel()
        try {
            closeParts(
                { pending?.cancel() },
                { session?.close() },
                { camera?.close() },
                { if (!writing) reader?.close() },
                { preview.release() },
                { order?.failed?.invoke(CaptureProblem.Lost) },
            )
        } finally {
            pending = null
            order = null
            onRetired.also { onRetired = null }?.invoke()
        }
    }

    /** A camera that is already gone can object, which must not keep the rest open. */
    private fun closeParts(vararg parts: () -> Unit) = closeAll(*parts) {
        Log.w("Clicada", "Part of the camera did not close cleanly.", it)
    }
}
