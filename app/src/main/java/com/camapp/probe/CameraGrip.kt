package com.camapp.probe

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/** The controls around the finder. Each is placed and sized by the [CameraBody]. */
internal class CameraControls(
    val counter: @Composable (Modifier) -> Unit,
    val shutter: @Composable (Modifier) -> Unit,
    val readout: @Composable (Modifier) -> Unit,
    val wheel: @Composable (Modifier) -> Unit,
    val lock: @Composable (Modifier) -> Unit,
    val grid: @Composable (Modifier) -> Unit,
    val darkroom: @Composable (Modifier) -> Unit,
)

/** The camera without its rail: a grip on both sides of the [finder] if it is [wide], or else one below. */
@Composable
internal fun CameraBody(
    wide: Boolean,
    controls: CameraControls,
    modifier: Modifier,
    finder: @Composable (Modifier) -> Unit,
) = FixedLettering(1.15f) {
    if (wide) WideBody(controls, modifier, finder) else TallBody(controls, modifier, finder)
}

@Composable
private fun WideBody(controls: CameraControls, modifier: Modifier, finder: @Composable (Modifier) -> Unit) = Row(modifier) {
    Column(
        Modifier.width(124.dp).fillMaxHeight().grip().padding(horizontal = 10.dp, vertical = 10.dp),
        Arrangement.SpaceEvenly,
        Alignment.CenterHorizontally,
    ) {
        controls.counter(Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
            controls.lock(Modifier.weight(1f).height(48.dp))
            controls.grid(Modifier.weight(1f).height(48.dp))
        }
        controls.darkroom(Modifier.fillMaxWidth().height(84.dp))
    }
    finder(Modifier.weight(1f).fillMaxHeight())
    BoxWithConstraints(Modifier.width(152.dp).fillMaxHeight().grip().padding(horizontal = 10.dp, vertical = 8.dp)) {
        val button = (maxHeight * .42f).coerceIn(64.dp, 108.dp)
        Column(Modifier.fillMaxSize(), Arrangement.SpaceEvenly, Alignment.CenterHorizontally) {
            controls.shutter(Modifier.size(button))
            controls.readout(Modifier.height(48.dp))
            controls.wheel(Modifier.fillMaxWidth().height(50.dp))
        }
    }
}

@Composable
private fun TallBody(controls: CameraControls, modifier: Modifier, finder: @Composable (Modifier) -> Unit) = Column(modifier) {
    finder(Modifier.weight(1f).fillMaxWidth())
    Box(Modifier.fillMaxWidth().grip().padding(start = 16.dp, end = 16.dp, top = 9.dp, bottom = 14.dp), Alignment.Center) {
        Column(Modifier.widthIn(max = 440.dp), Arrangement.spacedBy(14.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.Bottom) {
                controls.counter(Modifier.width(88.dp))
                controls.readout(Modifier.width(84.dp).height(48.dp))
                controls.wheel(Modifier.weight(1f).height(48.dp))
            }
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                controls.darkroom(Modifier.size(88.dp, 104.dp))
                controls.shutter(Modifier.size(110.dp))
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    controls.lock(Modifier.size(88.dp, 48.dp))
                    controls.grid(Modifier.size(88.dp, 48.dp))
                }
            }
        }
    }
}

private val gripBrush = Brush.verticalGradient(
    0f to Color(0xFF0C0C0C), .02f to Color(0xFF313232), .09f to TactilePalette.gripTop, .82f to Color(0xFF222222),
    1f to TactilePalette.gripBottom,
)

/** The leather that the camera is held by. */
private fun Modifier.grip() = drawBehind {
    drawRect(gripBrush)
    drawRect(noiseBrush(1.dp.toPx()), alpha = .1f)
}

/** The number that the next photo gets, turned from one to the other as on a mechanical counter. */
@Composable
internal fun FrameCounter(number: String, modifier: Modifier) = Column(
    modifier.clearAndSetSemantics { contentDescription = "Next photo is frame $number" },
    Arrangement.spacedBy(5.dp),
    Alignment.CenterHorizontally,
) {
    Text("Frame", color = Color(0xFFBCB5A8), fontFamily = engraved, fontSize = 14.sp, lineHeight = 16.sp)
    Row(
        Modifier.fillMaxWidth().height(42.dp).drawBehind { drawWindow() }.padding(start = 16.dp, end = 8.dp),
        Arrangement.SpaceEvenly,
        Alignment.CenterVertically,
    ) {
        for (digit in number) AnimatedContent(
            digit,
            transitionSpec = { slideInVertically(tween(220)) { it } togetherWith slideOutVertically(tween(220)) { -it } },
            label = "Counter",
        ) {
            Text("$it", color = Color(0xFFF6F0E2), fontFamily = engraved, fontSize = 29.sp, lineHeight = 34.sp)
        }
    }
}

private val drum = Brush.verticalGradient(
    0f to Color(0xFF020202), .48f to Color(0xFF242423), .54f to Color(0xFF1B1B1A), 1f to Color(0xFF020202),
)

/** The drums behind the window of the counter, and the arrow beside them. */
private fun DrawScope.drawWindow() {
    val round = CornerRadius(6.dp.toPx())
    val rim = 2.dp.toPx()
    drawRoundRect(Color(0x2BFFFFFF), Offset(0f, rim), Size(size.width, size.height + rim / 2), round)
    drawRoundRect(Color(0xFF0A0A0A), Offset(-rim, -rim), Size(size.width + 2 * rim, size.height + 2 * rim), round)
    drawRoundRect(drum, cornerRadius = round)
    val at = Offset(4.dp.toPx(), center.y)
    rotated(at) { drawPointer(Color(0xFFF0662C), at, 9.dp, 7.dp) }
}

private inline fun DrawScope.rotated(around: Offset, block: DrawScope.() -> Unit) {
    drawContext.canvas.save()
    drawContext.transform.rotate(-90f, around)
    block()
    drawContext.canvas.restore()
}

/** Takes the photo. It goes down while it is touched. */
@Composable
internal fun ShutterButton(ready: Boolean, modifier: Modifier, press: () -> Unit) {
    val touches = remember { MutableInteractionSource() }
    val touched by touches.collectIsPressedAsState()
    val depth by animateFloatAsState(if (touched) 1f else 0f, tween(60), label = "Shutter")
    val view = LocalView.current
    Canvas(
        modifier
            .clip(CircleShape)
            .clickable(touches, indication = null, enabled = ready, role = Role.Button) {
                view.thud()
                press()
            }
            .semantics { contentDescription = "Capture RAW photo" },
    ) { drawShutter(depth, ready) }
}

private val bezel = listOf(Color(0xFF8B8A86), Color(0xFF1A1A1A), Color(0xFF454547))
private val cap = arrayOf(
    0f to Color(0xFFC02D10), .78f to Color(0xFFDB4722), .87f to Color(0xFFFA7C54), 1f to Color(0xFFEF4E2A),
)

/** The button in its metal ring, pressed as far as [depth] from 0 to 1. */
private fun DrawScope.drawShutter(depth: Float, ready: Boolean) {
    val radius = size.minDimension / 2
    val unit = radius / 54 // It was drawn at 108 dp.
    drawCircle(Color(0xFF0D0E0F), radius)
    drawCircle(Brush.linearGradient(bezel), radius - 3 * unit)
    drawCircle(Color(0x80C9C9C6), radius - 3.5f * unit, style = Stroke(unit))
    val button = radius - 11 * unit
    drawCircle(Color(0xFF0B0706), button + 2.5f * unit)
    drawCircle(Color.Black, button, center + Offset(0f, 4 * unit * (1 - depth)), alpha = .7f)
    translate(top = 2 * unit * depth) {
        scale(1 - .035f * depth, center) {
            drawCircle(Brush.radialGradient(*cap, center = center + Offset(0f, button * .05f), radius = button), button)
            // The light from above on its edge, which goes once it is in the ring.
            val shine = Brush.verticalGradient(0f to Color(0xFFFFB58A), .4f to Color.Transparent, endY = size.height)
            drawCircle(shine, button - unit, alpha = 1 - .8f * depth, style = Stroke(1.6f * unit))
            drawCircle(Color.Black, button, alpha = .22f * depth)
            if (!ready) drawCircle(Color(0xFF1B1B1B), button, alpha = .5f)
        }
    }
}

/** The compensation in [stops]. A tap takes it back to 0. */
@Composable
internal fun ExposureReadout(stops: Float, enabled: Boolean, modifier: Modifier, reset: () -> Unit) {
    val value = evLabel(stops)
    Row(
        modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = reset)
            .clearAndSetSemantics {
                contentDescription = "Reset exposure"
                stateDescription = "EV $value"
            }
            .alpha(if (enabled) 1f else .5f)
            .padding(horizontal = 8.dp),
        Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        Alignment.CenterVertically,
    ) {
        Text("EV", color = TactilePalette.dim, fontFamily = engraved, fontSize = 14.sp, maxLines = 1)
        Text(value, color = Color(0xFFFFAD71), fontSize = 23.sp, fontWeight = FontWeight.Light, maxLines = 1, softWrap = false)
    }
}

/** How far the rim of the wheel moves for one stop, and the least for one step if a camera has many small ones. */
private val STOP_TRAVEL = 48.dp
private val LEAST_NOTCH = 6.dp

/**
 * Turns the exposure compensation through [range], in steps of so many [stops] each. A drag to the right makes the
 * photo brighter, and so does a tap on the right half, by one step.
 */
@Composable
internal fun ExposureWheel(
    step: Int,
    range: IntRange,
    stops: Float,
    enabled: Boolean,
    modifier: Modifier,
    turn: (Int) -> Unit,
) {
    val current by rememberUpdatedState(step)
    val turning by rememberUpdatedState(turn)
    val notch = maxOf(STOP_TRAVEL * stops, LEAST_NOTCH)
    val rolled by animateFloatAsState(step * notch.value, tween(100), label = "Wheel")
    Box(
        modifier
            .semantics {
                contentDescription = "Exposure compensation"
                stateDescription = "EV ${evLabel(step * stops)}"
                if (enabled) {
                    progressBarRangeInfo = ProgressBarRangeInfo(
                        step.toFloat(), range.first.toFloat()..range.last.toFloat(), range.last - range.first - 1,
                    )
                    setProgress { turning(it.roundToInt().coerceIn(range)); true }
                } else {
                    disabled()
                }
            }
            .pointerInput(enabled, range, notch) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val start = current
                    val slop = viewConfiguration.touchSlop
                    var dragged = false
                    while (true) {
                        val finger = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        val travel = finger.position.x - down.position.x
                        if (!finger.pressed) {
                            val side = if (down.position.x > size.width / 2) 1 else -1
                            // One that was taken away, such as by the system, has been consumed.
                            if (!dragged && !finger.isConsumed) turning((current + side).coerceIn(range))
                            break
                        }
                        dragged = dragged || abs(travel) > slop
                        if (dragged) {
                            finger.consume()
                            turning(wheelStep(start, travel - slop * travel.sign, notch.toPx(), range))
                        }
                    }
                }
            }
            // The pointer starts 12 dp above, and its smooth edge a little higher.
            .drawPart(enabled, spread = 14.dp) { drawWheel(rolled.dp.toPx()) }
            .padding(horizontal = 11.dp),
    ) {
        Text("−", Modifier.align(Alignment.CenterStart), Color.White, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        Text("+", Modifier.align(Alignment.CenterEnd), Color.White, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** The part of the wheel that sticks out of the camera, with its rim turned by [rolled] pixels. */
private fun DrawScope.drawWheel(rolled: Float) {
    val dp = 1.dp.toPx()
    val round = CornerRadius(7 * dp)
    drawRoundRect(Color(0xFF4E4E4E), Offset(-2 * dp, 4 * dp), Size(size.width + 4 * dp, size.height), round)
    drawRoundRect(Color(0xFF070707), Offset(-3 * dp, -3 * dp), Size(size.width + 6 * dp, size.height + 6 * dp), round)
    drawRect(Color(0xFF343434))
    val pitch = 7 * dp
    var left = rolled.mod(pitch) - pitch
    while (left < size.width) {
        val from = left.coerceAtLeast(0f)
        val until = (left + 3.4f * dp).coerceAtMost(size.width)
        if (until > from) {
            drawRect(Color(0xFF141414), Offset(from, 0f), Size(until - from, size.height))
            val edge = (left + 2.4f * dp).coerceIn(from, until)
            drawRect(Color(0xFF6F6F70), Offset(edge, 0f), Size(until - edge, size.height))
        }
        left += pitch
    }
    // It is round: lit in the middle, and in the shade where it goes into the camera.
    drawRect(Brush.verticalGradient(0f to Color(0x99000000), .18f to Color.Transparent, .38f to Color(0x1AFFFFFF),
        .6f to Color.Transparent, 1f to Color(0xA6000000)))
    drawRect(Brush.horizontalGradient(0f to Color.Black, .24f to Color.Transparent, .76f to Color.Transparent, 1f to Color.Black))
    drawPointer(Color(0xFFFF643A), Offset(center.x, -12 * dp), 10.dp, 8.dp)
}

/** Holds what [lockable] says while it is down, such as focus and exposure. If that is null, it can't do anything. */
@Composable
internal fun LockKey(
    locked: Boolean,
    lockable: String?,
    enabled: Boolean,
    modifier: Modifier,
    setLocked: (Boolean) -> Unit,
) = TactileKey(
    { setLocked(!locked) },
    modifier.semantics { stateDescription = if (locked) "On" else "Off" },
    pressed = locked,
    enabled = enabled && lockable != null,
    contentDescription = "Lock ${lockable ?: "focus"}",
) {
    Text("AF-L", color = LocalContentColor.current, fontFamily = engraved, fontSize = 16.sp, fontWeight = FontWeight.Medium,
        maxLines = 1, softWrap = false)
}

/** Shows lines at each third of the frame while it is down. */
@Composable
internal fun GridKey(shown: Boolean, modifier: Modifier, setShown: (Boolean) -> Unit) = TactileKey(
    { setShown(!shown) },
    modifier.semantics { stateDescription = if (shown) "On" else "Off" },
    pressed = shown,
    contentDescription = "Grid",
) { LineIcon(gridArt, LocalContentColor.current, Modifier.size(21.dp)) }

/** What the darkroom key says: that a photo is being saved, then which one it was, and otherwise how many there are. */
internal fun darkroomNote(saving: Boolean, saved: Boolean, number: Long?, photos: Int?): String = when {
    saving -> "Saving…"
    // It gets its number when it joins the roll, which storage can keep it from.
    saved -> if (number != null) "${frameLabel(number)} saved" else "Saved"
    photos == null -> "…"
    else -> if (photos == 1) "1 photo" else "$photos photos"
}

/**
 * The way to the darkroom, with a safelight that is [lit] after a photo was saved. The [note] says which one, or
 * how many there are, but the photo itself is only seen in the darkroom.
 */
@Composable
internal fun SafelightKey(note: String, lit: Boolean, enabled: Boolean, modifier: Modifier, open: () -> Unit) = TactileKey(
    open,
    modifier.semantics { if (lit) liveRegion = LiveRegionMode.Polite },
    enabled = enabled,
    contentDescription = "Darkroom, $note",
) {
    Box(Modifier.fillMaxSize()) {
        Canvas(Modifier.align(Alignment.TopEnd).padding(8.dp).size(7.dp)) {
            if (lit) {
                val glow = Brush.radialGradient(listOf(Color(0xB3FF5C30), Color.Transparent), radius = size.width * 1.5f)
                drawCircle(glow, size.width * 1.5f)
            }
            drawCircle(if (lit) Color(0xFFFF5C30) else Color(0xFF6B2113))
        }
        Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
            LineIcon(trayArt, Color(0xFFFF7A52), Modifier.padding(bottom = 3.dp).size(28.dp, 20.dp))
            Text("Darkroom", color = LocalContentColor.current, fontSize = 14.sp, lineHeight = 18.sp,
                fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false)
            Text(note, color = if (lit) TactilePalette.orangeGlow else Color(0xFFC3BCB0), fontSize = 13.sp, lineHeight = 17.sp,
                fontWeight = if (lit) FontWeight.Medium else FontWeight.Normal, maxLines = 1, softWrap = false)
        }
    }
}
