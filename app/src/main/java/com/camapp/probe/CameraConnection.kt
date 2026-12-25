package com.camapp.probe

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraManager

/** UI-thread handle. Discard callbacks belonging to a retired surface. */
internal class CameraConnection {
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
        val ui = context.mainExecutor
        lateinit var session: CameraSession
        session = CameraSession(manager, profile, texture, negatives,
            { value -> ui.execute { if (current === session) onStatus(value) } },
            { text -> ui.execute { if (current === session) onMessage(text) } },
        )
        current = session
        cameraQueue.post { session.open() }
    }

    fun exposure(index: Int) = current?.let { cameraQueue.post { it.setExposure(index) } }

    fun shoot(quadrant: Int) = current?.let { cameraQueue.post { it.shoot(quadrant) } }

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
