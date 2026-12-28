package com.camapp.probe

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import com.camapp.probe.render.Aspect
import com.camapp.probe.render.CameraKit
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/** What a kit takes in, for the finder: [aspect] is width to height on the screen, and [zoom] is from its widest lens. */
internal data class Framing(val aspect: Float, val zoom: Float) {
    companion object {
        /**
         * [landscape] is whether the photo will be at least as wide as high once it is upright. It is [turned] if it
         * lies on its side on the screen, as with a phone held sideways while the screen doesn't rotate.
         * [sensorAspect] is as in [Aspect.ratio].
         */
        fun of(kit: CameraKit, landscape: Boolean, turned: Boolean, sensorAspect: Float): Framing {
            val upright = kit.frameAspect(landscape, sensorAspect)
            return Framing(if (turned) 1 / upright else upright, kit.focalMm.toFloat() / CameraKit.WIDEST)
        }
    }
}

/**
 * Where a finder of [width] by [height] pixels shows the frame, at least [margin] from its edges. The frame stays as
 * large as fits, so it is the picture behind it that grows with the zoom, as the [CameraKit] crops the photo.
 */
internal class FinderLayout(width: Float, height: Float, margin: Float, private val framing: Framing) {
    val frame: Rect

    init {
        val room = Size((width - 2 * margin).coerceAtLeast(1f), (height - 2 * margin).coerceAtLeast(1f))
        frame = Rect(Offset(width / 2, height / 2), Size.Zero).inflateTo(fit(framing.aspect, room))
    }

    /** The size of a whole picture of this [aspect] around the same middle. It can be larger than the finder. */
    fun picture(aspect: Float): Size {
        // At the widest, the frame is the largest one of its shape inside the picture.
        val width = if (framing.aspect >= aspect) frame.width else frame.height * aspect
        return Size(width, width / aspect) * framing.zoom
    }
}

private fun Rect.inflateTo(size: Size) = Rect(center - Offset(size.width / 2, size.height / 2), size)

/** The largest size of this [aspect] inside [room]. */
internal fun fit(aspect: Float, room: Size): Size =
    if (room.width / room.height > aspect) Size(room.height * aspect, room.height) else Size(room.width, room.width / aspect)

/** What the counter shows for the frame with this [number]. It goes back to 1 after 999. */
internal fun counterReading(number: Long): String = "%03d".format((number - 1) % 999 + 1)

/** Where the exposure wheel ends up, having been at [start], after it was moved by [travel] with [notch] for each step. */
internal fun wheelStep(start: Int, travel: Float, notch: Float, range: IntRange): Int =
    (start + (travel / notch).roundToInt()).coerceIn(range)

/** What a compensation of so many stops looks like, with a real minus. Zero has no sign. */
internal fun evLabel(stops: Float): String {
    val tenths = (stops * 10).roundToInt()
    val sign = if (tenths > 0) "+" else if (tenths < 0) "−" else ""
    return "$sign${abs(tenths) / 10}.${abs(tenths) % 10}"
}

/** The shutter speeds of cameras, in fractions of a second. */
private val speeds = listOf(
    4, 5, 6, 8, 10, 13, 15, 20, 25, 30, 40, 50, 60, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000,
    1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800, 16000,
)

/** The nearest shutter speed that cameras have, such as 1/125. Slower ones than those are in seconds. */
internal fun shutterLabel(nanos: Long): String {
    val seconds = nanos / 1e9
    if (seconds >= .29) return "${evLabel(seconds.toFloat()).removePrefix("+")} s"
    val fraction = 1 / seconds.coerceAtLeast(1e-6)
    return "1/${speeds.minBy { abs(ln(it / fraction)) }}"
}
