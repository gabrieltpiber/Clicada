package com.camapp.probe

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BlendMode
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.RadialGradient
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlin.math.hypot
import kotlin.math.roundToInt

/** The space around the frame in the finder. */
internal const val FINDER_MARGIN_DP = 7

/**
 * The live preview, zoomed so that what the kit takes in fills the frame of its [FinderLayout], with the picture as
 * sharp as the lens is. It never has the colours of a film. If the camera supports it, a tap inside the frame goes
 * to [onMeter].
 */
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
    /** Around the [preview]. It is this that blurs, as a TextureView draws in a layer of its own. */
    private val glass = FrameLayout(context)
    private val dp = resources.displayMetrics.density
    private val reticle = Reticle(context)
    private var framing: Framing? = null
    private var optics = OpticMix()
    private var layout: FinderLayout? = null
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
        glass.addView(preview)
        addView(glass)
        addView(reticle)
        isClickable = profile.tap != null
    }

    /** Shows what [framing] takes in through [optics]. */
    fun show(framing: Framing, optics: OpticMix) {
        val reframed = framing != this.framing
        val refocused = optics != this.optics
        this.framing = framing
        this.optics = optics
        if (reframed) transformPreview() else if (refocused) blur()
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
        if (layout?.frame?.contains(Offset(x, y)) != true) return
        val point = picture.sensorPoint(x - (width - picture.width) / 2, y - (height - picture.height) / 2) ?: return
        // If the picture has turned or moved since, the spot is no longer at x, y.
        onMeter(point) { if (frame === picture) reticle.mark(x, y) }
    }

    private fun transformPreview() {
        val rotation = (display?.rotation ?: return) * 90
        val width = preview.width
        val height = preview.height
        val framing = framing
        if (width == 0 || height == 0 || framing == null) return
        val buffer = profile.preview
        val sideways = (profile.orientation - rotation) % 180 != 0
        val aspect = if (sideways) buffer.height.toFloat() / buffer.width else buffer.width.toFloat() / buffer.height
        val layout = FinderLayout(width.toFloat(), height.toFloat(), FINDER_MARGIN_DP * dp, framing)
        val shown = layout.picture(aspect)
        // As if in a view of just its own size, which can be larger than this one.
        val picture = PreviewFrame(shown.width.roundToInt(), shown.height.roundToInt(), buffer.width, buffer.height,
            profile.orientation, rotation)
        this.layout = layout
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
        blur()
    }

    /** Older versions of Android can't, and show the lens only by its light. See [drawOptics]. */
    private fun blur() {
        val frame = layout?.frame ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) glass.setRenderEffect(softness(optics, frame, dp))
    }
}

/**
 * How [optics] soften a picture whose frame is [frame], or null if they leave it sharp. Soft focus lays a blurred
 * picture over the sharp one, and plastic takes over from the sharp one towards the corners of the frame.
 */
@RequiresApi(Build.VERSION_CODES.S)
private fun softness(optics: OpticMix, frame: Rect, dp: Float): RenderEffect? {
    if (optics.soft <= 0 && optics.plastic <= 0) return null
    var picture = RenderEffect.createOffsetEffect(0f, 0f) // The sharp one.
    if (optics.soft > 0) {
        val veil = ColorMatrix().apply { setScale(1f, 1f, 1f, .34f * optics.soft) }
        val glow = RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(veil), blur(9 * dp))
        picture = RenderEffect.createBlendModeEffect(picture, glow, BlendMode.SCREEN)
    }
    if (optics.plastic > 0) {
        val black = Color.argb(optics.plastic, 0f, 0f, 0f)
        val rim = RadialGradient(frame.center.x, frame.center.y, hypot(frame.width, frame.height) / 2,
            intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, black, black), floatArrayOf(0f, .28f, .78f, 1f),
            Shader.TileMode.CLAMP)
        val smear = RenderEffect.createBlendModeEffect(blur(6 * dp), RenderEffect.createShaderEffect(rim), BlendMode.DST_IN)
        picture = RenderEffect.createBlendModeEffect(picture, smear, BlendMode.SRC_OVER)
    }
    return picture
}

@RequiresApi(Build.VERSION_CODES.S)
private fun blur(radius: Float) = RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)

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
        background = LayerDrawable(arrayOf(ring(4 * dp, 0x80000000.toInt()), ring(2 * dp, 0xFFF07A2C.toInt()))).apply {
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
