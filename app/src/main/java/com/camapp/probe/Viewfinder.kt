package com.camapp.probe

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.hardware.display.DisplayManager
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout

/** The live preview. If the camera supports it, a tap on the picture goes to [onMeter]. */
@SuppressLint("ViewConstructor")
internal class Viewfinder(
    context: Context,
    private val profile: CameraProfile,
    private val attach: (SurfaceTexture) -> Unit,
    private val detach: (SurfaceTexture) -> Unit,
    /** Calls back on the UI thread if the camera takes the tap. Only then is the spot marked. */
    private val onMeter: (SensorPoint, () -> Unit) -> Unit,
) : FrameLayout(context), TextureView.SurfaceTextureListener, DisplayManager.DisplayListener {
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val preview = TextureView(context)
    private val reticle = Reticle(context)
    private var frame: PreviewFrame? = null
    private var live = false
    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent) = true
        override fun onSingleTapUp(event: MotionEvent): Boolean {
            meter(event.x, event.y)
            return true
        }
    }).apply {
        // Otherwise a slow tap, or a second one soon after the first, would not count as a tap.
        setIsLongpressEnabled(false)
        setOnDoubleTapListener(null)
    }

    init {
        preview.surfaceTextureListener = this
        addView(preview)
        addView(reticle)
        isClickable = profile.tap != null
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        transformPreview()
        displays.registerDisplayListener(this, handler)
        attach(texture)
    }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        live = false
        displays.unregisterDisplayListener(this)
        detach(texture)
        return false
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = transformPreview()
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) { live = true }
    override fun onDisplayChanged(id: Int) { if (id == display?.displayId) transformPreview() }
    override fun onDisplayAdded(id: Int) = Unit
    override fun onDisplayRemoved(id: Int) = Unit

    // A touch meters where it lands. performClick has no position, so only accessibility services use it.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent) =
        if (profile.tap == null) super.onTouchEvent(event) else taps.onTouchEvent(event)

    override fun performClick(): Boolean {
        super.performClick()
        meter(width / 2f, height / 2f)
        return true
    }

    private fun meter(x: Float, y: Float) {
        if (profile.tap == null || !live) return
        val picture = frame ?: return
        val point = picture.sensorPoint(x, y) ?: return
        // If the picture has turned or moved since, the spot is no longer at x, y.
        onMeter(point) { if (frame === picture) reticle.mark(x, y) }
    }

    private fun transformPreview() {
        val rotation = (display?.rotation ?: return) * 90
        val width = preview.width
        val height = preview.height
        if (width == 0 || height == 0) return
        val picture = PreviewFrame(width, height, profile.preview.width, profile.preview.height,
            profile.orientation, rotation)
        frame = picture
        reticle.hide()
        // TextureView rotates the buffer for sensor orientation but stretches it to the view.
        // Its display rotation is undone after scaling, so a quarter turn swaps the sides to scale to.
        val turned = rotation % 180 != 0
        val upWidth = if (turned) picture.height else picture.width
        val upHeight = if (turned) picture.width else picture.height
        preview.setTransform(Matrix().apply {
            setScale(upWidth / width, upHeight / height, width / 2f, height / 2f)
            postRotate(-rotation.toFloat(), width / 2f, height / 2f)
        })
    }
}

/** Marks a tap for a moment. It shows where the camera was pointed, not whether it found focus. */
private class Reticle(context: Context) : View(context) {
    private val dp = resources.displayMetrics.density
    private val size = (72 * dp).toInt()
    private val fade = Runnable { animate().alpha(0f).setDuration(250) }

    init {
        layoutParams = FrameLayout.LayoutParams(size, size)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        alpha = 0f
        // The dark ring keeps the light one visible on a bright scene.
        background = LayerDrawable(arrayOf(ring(4 * dp, 0x80000000.toInt()), ring(2 * dp, 0xFFFFB76A.toInt()))).apply {
            val inset = dp.toInt()
            setLayerInset(1, inset, inset, inset, inset)
        }
    }

    private fun ring(stroke: Float, color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setStroke(stroke.toInt(), color)
    }

    fun mark(centerX: Float, centerY: Float) {
        hide()
        x = centerX - size / 2f
        y = centerY - size / 2f
        scaleX = 1.3f
        scaleY = 1.3f
        alpha = 1f
        animate().scaleX(1f).scaleY(1f).setDuration(150)
        // Not an animation delay, which is skipped when animations are turned off.
        postDelayed(fade, 1_200)
    }

    fun hide() {
        removeCallbacks(fade)
        animate().cancel()
        alpha = 0f
    }
}
