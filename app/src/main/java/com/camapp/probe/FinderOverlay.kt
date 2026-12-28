package com.camapp.probe

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.camapp.probe.render.Aspect
import com.camapp.probe.render.CameraKit
import com.camapp.probe.render.Optic
import kotlin.math.roundToInt

private const val CROSSFADE_MILLIS = 180

/** Shows [optic], after a short crossfade if another one was shown before it. */
@Composable
internal fun opticMix(optic: Optic): OpticMix {
    val goal = OpticMix.of(optic)
    val soft by animateFloatAsState(goal.soft, tween(CROSSFADE_MILLIS), label = "Soft focus")
    val vintage by animateFloatAsState(goal.vintage, tween(CROSSFADE_MILLIS), label = "Vintage")
    val plastic by animateFloatAsState(goal.plastic, tween(CROSSFADE_MILLIS), label = "Plastic")
    return OpticMix(soft, vintage, plastic)
}

/** What the finder says beside the picture. The [reading] is null as long as the camera doesn't tell. */
internal class FinderReadout(
    /** What AF-L holds right now, such as focus and exposure, or null while it is off. */
    val locked: String?,
    val grid: Boolean,
    val comparing: Boolean,
    val focalMm: Int,
    val aspect: Aspect,
    val reading: ExposureReading?,
    /** What to say instead of a picture, or null once there is one. */
    val waiting: String?,
)

/**
 * Lies over the [Viewfinder] with the same [framing] and [optics], and lets touches through except on its own
 * buttons. While it is [shut], nothing can be seen, as in a reflex camera during the exposure.
 */
@Composable
internal fun FinderOverlay(
    framing: Framing,
    optics: OpticMix,
    readout: FinderReadout,
    shut: Boolean,
    chooseFocal: (Int) -> Unit,
    chooseAspect: (Aspect) -> Unit,
    showReport: () -> Unit,
) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val density = LocalDensity.current
    val width = constraints.maxWidth.toFloat()
    val height = constraints.maxHeight.toFloat()
    val frame = with(density) { FinderLayout(width, height, FINDER_MARGIN_DP.dp.toPx(), framing).frame }
    Canvas(Modifier.fillMaxSize()) {
        inset(frame) { drawOptics(optics) }
        clipRect(frame.left, frame.top, frame.right, frame.bottom, ClipOp.Difference) { drawRect(Color(0x9E040404)) }
        inset(frame) {
            if (readout.grid) drawThirds()
            drawFrameMarks()
        }
        if (shut) drawRect(Color.Black)
    }
    if (shut) return@BoxWithConstraints
    // The words are all inside the frame, or all outside it if there is room above and below. So its line never
    // runs through them.
    val lift = with(density) { WORDS.toPx() }.let { if (frame.top >= it) it else 0f }
    FixedLettering(1.2f) {
        val room = with(density) { frame.width.toDp() }
        Box(
            Modifier
                .offset { IntOffset(frame.left.roundToInt(), (frame.top - lift).roundToInt()) }
                .size(room, with(density) { (frame.height + 2 * lift).toDp() })
                .padding(horizontal = if (room < NARROW) 6.dp else 10.dp, vertical = if (lift > 0) 0.dp else 6.dp),
        ) { FinderWords(readout, chooseFocal, chooseAspect, showReport, room) }
    }
}

/** The height of a line of words in the finder, and the least width of a button there. */
private val WORDS = 48.dp

/** A frame below this width has no room for two groups of words in one line. */
private val NARROW = 230.dp

/** From this width on, the aperture has room beside everything else. */
private val ROOMY = 300.dp

/**
 * [room] is the width of the frame. In a narrow one, such as an upright one on a phone that lies on its side, only what
 * matters most is there, and the words on the left and on the right don't share a line.
 */
@Composable
private fun BoxScope.FinderWords(
    readout: FinderReadout,
    chooseFocal: (Int) -> Unit,
    chooseAspect: (Aspect) -> Unit,
    showReport: () -> Unit,
    room: Dp,
) {
    val narrow = room < NARROW
    // In a narrow frame, the lenses take up the whole first line, and the exposure the whole last one.
    val inward = if (narrow) WORDS else 0.dp
    Box(Modifier.align(Alignment.TopStart).padding(start = 6.dp, top = inward).heightIn(min = WORDS), Alignment.Center) {
        val locked = readout.locked
        val state = if (locked != null) "${locked.replaceFirstChar(Char::uppercase)} locked" else "Single autofocus"
        FinderText(
            if (locked != null) "AF-L" else "AF-S",
            if (locked != null) TactilePalette.orangeGlow else Color.White,
            Modifier.semantics { contentDescription = state },
            weight = if (locked != null) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
    Row(Modifier.align(Alignment.TopEnd).selectableGroup()) {
        for (focal in CameraKit.FOCALS) FocalButton(focal, focal == readout.focalMm) { chooseFocal(focal) }
    }
    if (readout.waiting != null) {
        val place = Modifier.align(Alignment.Center).semantics { liveRegion = LiveRegionMode.Polite }
        FinderText(readout.waiting, Color.White, place)
    }
    if (readout.comparing) {
        val shape = RoundedCornerShape(8.dp)
        FinderText(
            "Standard · Comparison only",
            Color.White,
            Modifier
                .align(Alignment.BottomCenter)
                .wrapContentWidth(unbounded = true)
                .padding(bottom = 58.dp + inward)
                .background(Color(0xD6080808), shape)
                .border(1.dp, TactilePalette.orangeGlow.copy(alpha = .75f), shape)
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            size = 14.sp,
        )
    }
    // The exposure gives way if both have to share a line that is too short for them.
    val beside = if (narrow) 0.dp else WORDS
    Telemetry(readout.reading, narrow, room >= ROOMY, Modifier.align(Alignment.BottomStart).padding(end = beside), showReport)
    AspectButton(readout.aspect, Modifier.align(Alignment.BottomEnd).padding(bottom = inward), chooseAspect)
}

/** What the frame is cut to, engraved in a small frame. A tap changes it to the next one. */
@Composable
private fun AspectButton(aspect: Aspect, modifier: Modifier, choose: (Aspect) -> Unit) {
    val view = LocalView.current
    Box(
        modifier
            .size(WORDS)
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClickLabel = "Change to ${aspect.next.label}", role = Role.Button) {
                view.tick()
                choose(aspect.next)
            }
            .semantics {
                contentDescription = "Frame crop: ${aspect.label}"
                liveRegion = LiveRegionMode.Polite
            },
        Alignment.Center,
    ) {
        val cut = aspect != Aspect.Full
        Box(
            Modifier
                .size(40.dp, 24.dp)
                .border(1.dp, if (cut) TactilePalette.orangeGlow else Color(0xA6FFFFFF), RoundedCornerShape(3.dp)),
            Alignment.Center,
        ) { FinderText(aspect.label, Color.White, size = 13.sp, weight = if (cut) FontWeight.SemiBold else FontWeight.Normal) }
    }
}

@Composable
private fun FocalButton(focal: Int, chosen: Boolean, choose: () -> Unit) = Box(
    Modifier
        .size(WORDS)
        .drawBehind {
            if (!chosen) return@drawBehind
            val line = 2.dp.toPx()
            drawRect(TactilePalette.orange, Offset(size.width * .26f, size.height - 11.dp.toPx()), Size(size.width * .48f, line))
        }
        .selectable(chosen, role = Role.RadioButton, onClick = choose)
        .semantics { contentDescription = "$focal millimetre lens" },
    Alignment.Center,
) {
    FinderText("$focal", if (chosen) Color.White else Color(0xC7FFFFFF), weight = if (chosen) FontWeight.SemiBold else FontWeight.Normal)
}

/** How the camera exposes right now, as far as it tells. A tap on it opens the report about the sensor. */
@Composable
private fun Telemetry(
    reading: ExposureReading?,
    narrow: Boolean,
    roomy: Boolean,
    modifier: Modifier,
    showReport: () -> Unit,
) = Row(
    modifier
        .sizeIn(minWidth = WORDS, minHeight = WORDS)
        .clip(RoundedCornerShape(6.dp))
        .clickable(onClickLabel = "Open the camera report", role = Role.Button, onClick = showReport)
        .padding(horizontal = 6.dp),
    Arrangement.spacedBy(9.dp),
    Alignment.CenterVertically,
) {
    if (reading != null) {
        FinderText(shutterLabel(reading.nanos), Color.White, size = if (narrow) 16.sp else 20.sp, weight = FontWeight.Light)
        reading.aperture?.takeIf { roomy }?.let { FinderText("f/%.1f".format(it), Color.White, size = 13.sp) }
        FinderText("ISO ${reading.iso}", Color.White, size = 13.sp)
    }
    // The mark of the report, which is there even if the camera tells nothing.
    Box(
        Modifier.size(15.dp).border(1.dp, Color(0xA6FFFFFF), RoundedCornerShape(50))
            .semantics { contentDescription = "Camera report" },
        Alignment.Center,
    ) { FinderText("i", Color(0xC7FFFFFF), size = 10.sp) }
}

/** Words with a shadow, as the scene behind them can be bright. */
@Composable
private fun FinderText(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    size: TextUnit = 15.sp,
    weight: FontWeight = FontWeight.Normal,
) = Text(
    text, modifier, color, fontSize = size, fontWeight = weight, maxLines = 1, softWrap = false, textAlign = TextAlign.Center,
    style = LocalTextStyle.current.copy(lineHeight = size, shadow = Shadow(Color(0xCC000000), Offset(0f, 1f), 5f)),
)

private inline fun DrawScope.inset(frame: Rect, block: DrawScope.() -> Unit) =
    inset(frame.left, frame.top, size.width - frame.right, size.height - frame.bottom, block)

private fun DrawScope.drawThirds() {
    val line = 1.dp.toPx()
    val color = Color(0x80FFFFFF)
    for (third in 1..2) {
        val x = size.width * third / 3
        val y = size.height * third / 3
        drawLine(color, Offset(x, 0f), Offset(x, size.height), line)
        drawLine(color, Offset(0f, y), Offset(size.width, y), line)
    }
}

/** The line around the frame, and a mark in each of its corners. */
private fun DrawScope.drawFrameMarks() {
    val line = 1.dp.toPx()
    drawRect(Color(0x59FFFFFF), style = Stroke(line))
    val gap = 7.dp.toPx()
    val arm = 18.dp.toPx()
    val color = Color(0xE0FFFFFF)
    for (x in listOf(gap, size.width - gap)) for (y in listOf(gap, size.height - gap)) {
        val inward = Offset(if (x < size.width / 2) arm else -arm, if (y < size.height / 2) arm else -arm)
        drawLine(color, Offset(x, y), Offset(x + inward.x, y), line)
        drawLine(color, Offset(x, y), Offset(x, y + inward.y), line)
    }
}
