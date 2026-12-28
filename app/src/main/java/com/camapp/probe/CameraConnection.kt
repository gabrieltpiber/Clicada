package com.camapp.probe

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper

/** Shared by all connections, and only used on the [cameraQueue]. */
private val cameraTurn = CameraTurn()

/** UI-thread handle. Discard callbacks belonging to a retired surface. */
internal class CameraConnection {
    private val ui = Handler(Looper.getMainLooper())
    private var current: CameraSession? = null

    fun attach(
        context: Context,
        profile: CameraProfile,
        texture: SurfaceTexture,
        negatives: Negatives,
        onStatus: (CameraStatus) -> Unit,
        onReading: (ExposureReading) -> Unit,
        onRefusal: (String) -> Unit,
    ) {
        val manager = context.getSystemService(CameraManager::class.java)
        lateinit var session: CameraSession
        session = CameraSession(manager, profile, texture, negatives,
            { value -> ui.post { if (current === session) onStatus(value) } },
            { value -> ui.post { if (current === session) onReading(value) } },
            { text -> ui.post { if (current === session) onRefusal(text) } },
        )
        current = session
        cameraQueue.post { cameraTurn.begin { session.open() } }
    }

    fun exposure(index: Int) = current?.let { cameraQueue.post { it.setExposure(index) } }

    /** See [CameraSession.setLocked]. */
    fun setLocked(locked: Boolean) = current?.let { cameraQueue.post { it.setLocked(locked) } }

    /** Calls [onAimed] if the camera takes the tap. */
    fun meter(point: SensorPoint, onAimed: () -> Unit) {
        val session = current ?: return
        cameraQueue.post {
            session.meter(point) { ui.post { if (current === session) onAimed() } }
        }
    }

    /**
     * See [CameraSession.shoot]. Neither [onSaved] nor [onProblem] is ever dropped, as the user has to hear what
     * became of the photo even if the surface is gone. [onAccepted] comes before either of them, on the thread
     * of the camera, and not at all if the camera takes no photo now.
     */
    fun shoot(
        quadrant: Int,
        recipe: Recipe,
        onAccepted: () -> Unit,
        onSaved: (Negatives.Capture) -> Unit,
        onProblem: (CaptureProblem) -> Unit,
    ) = current?.let { cameraQueue.post { it.shoot(quadrant, recipe, onAccepted, onSaved, onProblem) } }

    /** See [CameraSession.retire]. The [texture] stays until the camera is closed. */
    fun detach(texture: SurfaceTexture) {
        val previous = current
        current = null
        cameraQueue.post {
            if (previous == null) texture.release() else cameraTurn.end(previous::retire, texture::release)
        }
    }
}
