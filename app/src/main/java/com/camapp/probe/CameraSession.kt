package com.camapp.probe

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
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
    }

    private fun updatePreview() {
        val stream = session ?: return
        val request = stream.device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        request.addTarget(preview)
        request.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, compensation)
        stream.setRepeatingRequest(request.build(), null, cameraQueue)
    }

    fun shoot(quadrant: Int) = guarded {
        val device = camera ?: return@guarded
        val stream = session ?: return@guarded
        val target = reader?.surface ?: return@guarded
        if (pending != null || writing) return@guarded
        if (!negatives.hasRoom(requireNotNull(profile.raw))) {
            message("Not enough space to save a DNG.")
            return@guarded
        }
        val rotation = captureRotation(profile.orientation, quadrant)
        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(target)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, compensation)
            set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            val modes = profile.info[CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES]
            if (modes?.contains(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON) == true) {
                set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            }
        }.build()
        status(CameraStatus.Capturing)
        val shot = Shot<Image, TotalCaptureResult>(
            { frame, result -> write(frame, result, rotation) },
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

    private fun write(image: Image, result: TotalCaptureResult, rotation: Int) {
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
                image.use { negatives.save(profile, result, it, rotation) }
            }
            cameraQueue.post {
                writing = false
                if (closed) {
                    reader?.close()
                    return@post
                }
                val feedback = outcome.fold(
                    onSuccess = {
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
        pending?.cancel()
        pending = null
        session?.close()
        camera?.close()
        if (!writing) reader?.close()
        preview.release()
    }
}
