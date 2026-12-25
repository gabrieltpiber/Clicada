package com.camapp.probe

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.view.TextureView
import kotlin.math.min

internal class Viewfinder(
    context: Context,
    private val profile: CameraProfile,
    private val attach: (SurfaceTexture) -> Unit,
    private val detach: (SurfaceTexture) -> Unit,
) : TextureView(context), TextureView.SurfaceTextureListener, DisplayManager.DisplayListener {
    private val displays = context.getSystemService(DisplayManager::class.java)

    init { surfaceTextureListener = this }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        transformPreview()
        displays.registerDisplayListener(this, handler)
        attach(texture)
    }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        displays.unregisterDisplayListener(this)
        detach(texture)
        return false
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = transformPreview()
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
    override fun onDisplayChanged(id: Int) { if (id == display?.displayId) transformPreview() }
    override fun onDisplayAdded(id: Int) = Unit
    override fun onDisplayRemoved(id: Int) = Unit

    private fun transformPreview() {
        val rotation = (display?.rotation ?: return) * 90
        if (width == 0 || height == 0) return
        // TextureView rotates the buffer for sensor orientation but stretches it to the view.
        val portrait = profile.orientation % 180 != 0
        val w = (if (portrait) profile.preview.height else profile.preview.width).toFloat()
        val h = (if (portrait) profile.preview.width else profile.preview.height).toFloat()
        val scale = if (rotation % 180 == 0) min(width / w, height / h)
            else min(width / h, height / w)
        setTransform(Matrix().apply {
            setScale(scale * w / width, scale * h / height, width / 2f, height / 2f)
            postRotate(-rotation.toFloat(), width / 2f, height / 2f)
        })
    }
}
