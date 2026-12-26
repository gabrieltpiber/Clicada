package com.camapp.probe

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper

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
        onMessage: (String) -> Unit,
    ) {
        val manager = context.getSystemService(CameraManager::class.java)
        lateinit var session: CameraSession
        session = CameraSession(manager, profile, texture, negatives,
            { value -> ui.post { if (current === session) onStatus(value) } },
            { text -> ui.post { if (current === session) onMessage(text) } },
        )
        current = session
        cameraQueue.post { session.open() }
    }

    fun exposure(index: Int) = current?.let { cameraQueue.post { it.setExposure(index) } }

    /** Calls [onAimed] if the camera takes the tap. */
    fun meter(point: SensorPoint, onAimed: () -> Unit) {
        val session = current ?: return
        cameraQueue.post {
            session.meter(point) { ui.post { if (current === session) onAimed() } }
        }
    }

    /** See [CameraSession.shoot]. [onSaved] is never dropped, as the photo is there whatever became of the surface. */
    fun shoot(quadrant: Int, recipe: Recipe, onSaved: (Negatives.Capture) -> Unit) =
        current?.let { cameraQueue.post { it.shoot(quadrant, recipe, onSaved) } }

    fun detach(texture: SurfaceTexture) {
        val previous = current
        current = null
        cameraQueue.post {
            try {
                previous?.close()
            } finally {
                texture.release()
            }
        }
    }
}
