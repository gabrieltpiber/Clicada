package com.camapp.probe

import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.withSaveLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.DeviceFontFamilyName
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.camapp.probe.render.Aspect
import com.camapp.probe.render.FilmBody
import com.camapp.probe.render.Look
import com.camapp.probe.render.Optic

internal object TactilePalette {
    val orange = Color(0xFFF07A2C)
    val orangeGlow = Color(0xFFFF9B63)
    val brass = Color(0xFFD8B97F)
    val dim = Color(0xFFAAA6A0)
    val paper = Color(0xFFF6F5F2)
    val bodyBg = Color(0xFF050505)
    val gripTop = Color(0xFF28292A)
    val gripBottom = Color(0xFF161616)
    val darkroomBg = Color(0xFF0F0B0A)
    val darkroomGlow = Color(0x4D962414)
    val printRailTop = Color(0xFF4B2D27)
    val printRailBottom = Color(0xFF0F0908)
    val printAccent = Color(0xFFFFAC84)
    val resetArmed = Color(0xFFA5341A)
}

/** A part of the kit that can be changed, and the sheet that does it. */
internal enum class KitSheet { Body, Lens, Film }

/** The narrow lettering that is engraved in the camera. */
internal val engraved = FontFamily(Font(DeviceFontFamilyName("sans-serif-condensed")))

/** For each step of something that turns. */
internal fun View.tick() {
    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
}

/** For something that is pressed or clicks into place. */
internal fun View.thud() {
    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
}

/** Lettering on the camera only grows up to [most] times, as the camera around it can't. */
@Composable
internal fun FixedLettering(most: Float, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    CompositionLocalProvider(
        LocalDensity provides Density(density.density, density.fontScale.coerceAtMost(most)),
        content = content,
    )
}

/** What a key is made of: its colours from top to bottom, [up] and [down], and its [edge] in the light. */
internal enum class KeyFinish(val up: List<Color>, val down: List<Color>, val edge: Color) {
    Camera(
        up = listOf(Color(0xFF3E3F40), Color(0xFF1F1F1F)),
        down = listOf(Color(0xFF1A1A1A), Color(0xFF2A2A2A)),
        edge = Color(0x42FFFFFF),
    ),
    Darkroom(
        up = listOf(Color(0xFF3F3634), Color(0xFF221C1B)),
        down = listOf(Color(0xFF191413), Color(0xFF2A2220)),
        edge = Color(0x3DFFFFFF),
    ),
    Load(
        up = listOf(Color(0xFFD94D28), Color(0xFFB43112)),
        down = listOf(Color(0xFF8F2A10), Color(0xFFA83316)),
        edge = Color(0xFFFFB99C),
    ),
}

/** A key of the camera, or of the [darkroom]. See [PlateKey]. */
@Composable
internal fun TactileKey(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    pressed: Boolean = false,
    enabled: Boolean = true,
    darkroom: Boolean = false,
    contentDescription: String? = null,
    content: @Composable BoxScope.() -> Unit,
) = PlateKey(
    if (darkroom) KeyFinish.Darkroom else KeyFinish.Camera,
    onClick, modifier, pressed, enabled, contentDescription, content,
)

/** A key that stands out of its surroundings. It is down while it is touched, and as long as it is [pressed]. */
@Composable
internal fun PlateKey(
    finish: KeyFinish,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    pressed: Boolean = false,
    enabled: Boolean = true,
    contentDescription: String? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val touches = remember { MutableInteractionSource() }
    val touched by touches.collectIsPressedAsState()
    val down = pressed || touched
    val travel by animateDpAsState(if (down) 2.dp else 0.dp, tween(60), label = "Key")
    val view = LocalView.current
    Box(
        modifier
            .clickable(touches, indication = null, enabled, role = Role.Button) {
                view.thud()
                onClick()
            }
            .semantics { if (contentDescription != null) this.contentDescription = contentDescription }
            .offset { IntOffset(0, travel.roundToPx()) } // Of all that follows, so the whole key goes down.
            .drawPart(enabled, plateSpread) { drawPlate(finish, down) },
        Alignment.Center,
    ) {
        val ink = if (pressed) TactilePalette.orangeGlow else TactilePalette.paper
        CompositionLocalProvider(LocalContentColor provides ink) { content() }
    }
}

/**
 * Draws a [part] of the camera behind what is on it, and dims both as one unless it is [enabled]. The part can
 * leave the bounds by up to [spread], such as with its rim.
 *
 * This is one modifier that is always there. With an alpha that comes and goes after the one that draws, the part
 * vanished on a Galaxy S23 once it was enabled. A layer with an alpha would cut off all that is out of bounds.
 */
internal fun Modifier.drawPart(enabled: Boolean, spread: Dp, part: DrawScope.() -> Unit): Modifier = drawWithContent {
    if (enabled) {
        part()
        drawContent()
    } else {
        val bounds = Rect(Offset.Zero, size).inflate(spread.toPx())
        drawIntoCanvas { canvas ->
            canvas.withSaveLayer(bounds, dimmed) {
                part()
                drawContent()
            }
        }
    }
}

private val dimmed = Paint().apply { alpha = .45f }

/** How far the rim of a key goes around it. */
private val plateRim = 2.dp

/** How far a key goes out of bounds: its shadow is as large as the rim, and lies lower by as much again. */
private val plateSpread = plateRim * 3

private fun DrawScope.drawPlate(finish: KeyFinish, down: Boolean) {
    val rim = plateRim.toPx()
    val round = CornerRadius(7.dp.toPx())
    val rimRound = CornerRadius(9.dp.toPx())
    val outer = Size(size.width + 2 * rim, size.height + 2 * rim)
    if (!down) drawRoundRect(Color.Black, Offset(-rim, rim), outer, rimRound, alpha = .55f)
    drawRoundRect(Color(0xFF0B0B0C), Offset(-rim, -rim), outer, rimRound)
    if (!down) drawRoundRect(finish.edge, cornerRadius = round)
    // A little lower than the edge, which catches the light above it.
    val top = if (down) rim else 1.dp.toPx()
    val colors = if (down) finish.down else finish.up
    drawRoundRect(Brush.verticalGradient(colors), Offset(0f, top), Size(size.width, size.height - top), round)
}

/** A small triangle that points down, with the middle of its upper edge at [at]. */
internal fun DrawScope.drawPointer(color: Color, at: Offset, width: Dp, height: Dp) {
    val half = width.toPx() / 2
    val triangle = Path().apply {
        moveTo(at.x - half, at.y)
        lineTo(at.x + half, at.y)
        lineTo(at.x, at.y + height.toPx())
        close()
    }
    drawPath(triangle, color)
}

/** The colours of the rail from top to bottom, with a thin lit edge above and a dark one below. */
private fun railBrush(colors: List<Color>) =
    Brush.verticalGradient(0f to colors[0], .08f to colors[1], .88f to colors[2], 1f to colors[3])

private val cameraRail = railBrush(listOf(Color(0xFF383939), Color(0xFF242525), Color(0xFF1D1D1D), Color(0xFF0D0D0D)))
private val printRail =
    railBrush(listOf(TactilePalette.printRailTop, Color(0xFF33201C), Color(0xFF251714), TactilePalette.printRailBottom))

/** From this width on, the icons of the rail go beside the names instead of above them. An S23 on its side has it. */
private val wideRail = 680.dp

/**
 * The kit in use, and the way to change it. A tap on a part asks for its [KitSheet]. The lens can also be held to
 * see the picture without it, unless this is about a print ([printMode]) or a sheet is open. That calls
 * [onPeekChange] with true, and with false once the hold ends, whatever ends it. [landscape] and [sensorAspect]
 * are as in [Aspect.ratio].
 */
@Composable
internal fun EquipmentRail(
    body: FilmBody,
    aspect: Aspect,
    optic: Optic,
    look: Look,
    openSheet: KitSheet?,
    printMode: Boolean,
    landscape: Boolean,
    sensorAspect: Float,
    enabled: Boolean = true,
    onSelectSheet: (KitSheet) -> Unit,
    peeking: Boolean = false,
    onPeekChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) = BoxWithConstraints(modifier.fillMaxWidth()) {
    val wide = maxWidth >= wideRail
    val tint = if (printMode) TactilePalette.printAccent else TactilePalette.brass
    val comparable = !printMode && optic != Optic.Standard && openSheet == null
    val name: (KitSheet) -> String = { if (printMode) "Print ${it.name.lowercase()}" else it.name }
    FixedLettering(1.3f) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = if (wide) 54.dp else 68.dp)
                .height(IntrinsicSize.Min)
                .drawBehind {
                    drawRect(if (printMode) printRail else cameraRail)
                    drawRect(noiseBrush(1.dp.toPx()), alpha = .07f)
                    drawRect(Color.Black, size = Size(size.width, 2.dp.toPx()))
                    drawRect(Color(0x33FFFFFF), Offset(0f, 2.dp.toPx()), Size(size.width, 1.dp.toPx()))
                },
        ) {
            val slot = Modifier.weight(1f)
            RailSlot(name(KitSheet.Body), body.label, tint, wide, enabled, openSheet == KitSheet.Body,
                { onSelectSheet(KitSheet.Body) }, slot,
                lines = 2, // "Medium Format" needs them with large lettering.
                cue = aspect.label.takeIf { aspect != Aspect.Full },
                spoken = body.labelWith(aspect),
            ) { BodyIcon(aspect, landscape, sensorAspect, tint, it) }
            RailSlot(name(KitSheet.Lens), optic.label, tint, wide, enabled, openSheet == KitSheet.Lens,
                { onSelectSheet(KitSheet.Lens) },
                slot.holdToCompare(comparable && enabled, peeking, onPeekChange),
                cue = (if (peeking) "Release" else "Hold to compare").takeIf { comparable },
                held = comparable && peeking,
            ) { LensIcon(tint, it) }
            RailSlot(name(KitSheet.Film), look.label, tint, wide, enabled, openSheet == KitSheet.Film,
                { onSelectSheet(KitSheet.Film) }, slot) {
                val edge = RoundedCornerShape(4.dp)
                FilmCartonSwatch(look, it.clip(edge).border(1.dp, Color(0xFF090909), edge))
            }
        }
    }
}

/** How long the lens has to be held for a comparison. Anything shorter is a tap. */
private const val HOLD_MILLIS = 260L

/**
 * Calls [onChange] with true once this is held for longer than a tap, and with false when the finger leaves or the
 * hold ends otherwise. A hold isn't a click as well.
 */
@Composable
private fun Modifier.holdToCompare(enabled: Boolean, held: Boolean, onChange: (Boolean) -> Unit): Modifier {
    val change by rememberUpdatedState(onChange)
    val view = LocalView.current
    if (!enabled) return this
    return pointerInput(Unit) {
        awaitEachGesture {
            // Ahead of the click, which must not see the end of a hold.
            val finger = awaitFirstDown(requireUnconsumed = false, PointerEventPass.Initial).id
            try {
                withTimeout(HOLD_MILLIS) { waitForUpOrCancellation(PointerEventPass.Initial) }
            } catch (_: PointerEventTimeoutCancellationException) {
                view.tick()
                change(true)
                try {
                    do {
                        val changes = awaitPointerEvent(PointerEventPass.Initial).changes
                        changes.forEach { it.consume() }
                    } while (changes.any { it.id == finger && it.pressed })
                } finally {
                    change(false)
                }
            }
        }
    }.semantics {
        // For those who can't hold it, such as with a screen reader.
        customActions = listOf(CustomAccessibilityAction(if (held) "Stop comparing" else "Compare with Standard") {
            change(!held)
            true
        })
    }
}

/**
 * One part of the kit. Its [value] can take up so many [lines]. The [cue] is a smaller word on it, such as what holding
 * it does, and is lit while it is [held]. A screen reader says [spoken] for the value and the cue.
 */
@Composable
private fun RailSlot(
    label: String,
    value: String,
    tint: Color,
    wide: Boolean,
    enabled: Boolean,
    open: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
    lines: Int = 1,
    cue: String? = null,
    spoken: String = value,
    held: Boolean = false,
    icon: @Composable (Modifier) -> Unit,
) {
    val touches = remember { MutableInteractionSource() }
    val touched by touches.collectIsPressedAsState()
    val name: @Composable (Modifier) -> Unit = {
        Text(label, it, color = tint, fontFamily = engraved, fontSize = 14.sp, lineHeight = 17.sp, maxLines = 1)
    }
    val hint: @Composable (Modifier) -> Unit = {
        val ink = if (held) TactilePalette.orangeGlow else Color(0xFFC3BFB8)
        if (cue != null) Text(cue, it, color = ink, fontFamily = engraved, fontSize = 13.sp, lineHeight = 15.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    val chosen: @Composable () -> Unit = {
        Text(value, color = TactilePalette.paper, fontSize = if (wide) 17.sp else 14.sp, lineHeight = 20.sp,
            fontWeight = FontWeight.Medium, maxLines = lines, overflow = TextOverflow.Ellipsis)
    }
    Box(
        modifier
            .fillMaxHeight()
            .drawPart(enabled, spread = 0.dp) {
                drawSlot(sunken = open || touched || held, open, notch = if (wide) 34.dp else 15.dp)
            }
            .clickable(touches, indication = null, enabled, role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = "$label: $spoken"
                if (open) stateDescription = "Open"
            },
        Alignment.CenterStart,
    ) {
        if (wide) {
            Row(Modifier.padding(start = 18.dp, end = 16.dp, top = 6.dp, bottom = 3.dp),
                Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                icon(Modifier.size(32.dp))
                Column(Modifier.weight(1f)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        name(Modifier.alignByBaseline())
                        hint(Modifier.weight(1f, fill = false).alignByBaseline())
                    }
                    chosen()
                }
                LineIcon(wedgeArt, TactilePalette.dim, Modifier.size(12.dp, 8.dp).rotate(if (open) 180f else 0f))
            }
        } else {
            Column(Modifier.align(Alignment.TopStart).padding(start = 10.dp, end = 8.dp, top = 9.dp, bottom = 3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    name(Modifier)
                    Spacer(Modifier.weight(1f))
                    icon(Modifier.size(22.dp))
                }
                chosen()
                hint(Modifier)
            }
        }
    }
}

private val wedgeArt = LineArt(12f, 8f, "M1 7l5-5 5 5")

private fun DrawScope.drawSlot(sunken: Boolean, open: Boolean, notch: Dp) {
    val line = 1.dp.toPx()
    if (sunken) drawRect(Color.Black, alpha = .42f)
    // The groove to the next one.
    drawRect(Color(0xFF0A0A0A), Offset(size.width - 2 * line, 0f), Size(line, size.height))
    drawRect(Color(0x1AFFFFFF), Offset(size.width - line, 0f), Size(line, size.height))
    drawPointer(if (open) Color(0xFFFF7A3C) else Color(0xFFA4512A), Offset(notch.toPx(), 3 * line), 9.dp, 6.dp)
}
