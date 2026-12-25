package com.camapp.probe

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.camapp.probe.Inspection.Outcome
import kotlin.math.roundToInt

/** A finger needs this much. */
private val touchSide = 48.dp

/** A close look at one part of the open photo. Going back leads to the whole frame. */
@Composable
internal fun Microscope(model: DarkroomModel, inspection: Inspection, title: String) {
    val inspector = model.inspector
    val wholeFrame = { model.inspect(InspectionMode.Frame) }
    // Goes before the darkroom's own handler, which closes the photo.
    BackHandler(onBack = wholeFrame)
    val outcome = inspection.outcome
    Workbench(
        title,
        wholeFrame,
        content = { modifier ->
            Box(modifier.background(Color.Black), Alignment.Center) {
                FieldView(inspection, inspector::retry, wholeFrame)
            }
        },
        caption = { InspectionCaption(inspection) },
        controls = {
            ModeBar(inspection.loupe.mode) { model.inspect(it) }
            // Where nothing can be shown, there is no use in moving about.
            if (outcome !is Outcome.Failed || outcome.canRetry) {
                Row(
                    Modifier.padding(horizontal = gutter),
                    Arrangement.spacedBy(16.dp),
                    Alignment.CenterVertically,
                ) {
                    Overview(inspection.overview, inspection.loupe, inspector::moveTo, Modifier.weight(1f))
                    StepPad(inspection.loupe, inspector::step)
                }
                Box(Modifier.padding(horizontal = gutter)) {
                    CompareChip(
                        inspection.comparing,
                        inspection.comparable,
                        label = "Neutral render",
                        description = "Compare with Neutral render",
                        compare = inspector::compare,
                    )
                }
            }
            StatusLine(
                model.status,
                hint = if (outcome is Outcome.Failed) "The finished scan is still in Frame."
                else "Tap the small photo or use the arrows to move.",
                style = MaterialTheme.typography.bodySmall,
            )
        },
    )
}

/** Without a photo to look at, it isn't [enabled]. */
@Composable
internal fun ModeBar(chosen: InspectionMode, enabled: Boolean = true, choose: (InspectionMode) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val option: @Composable (InspectionMode, Modifier) -> Unit = { mode, modifier ->
        Option(mode == chosen, { choose(mode) }, modifier, enabled) {
            Text(
                mode.name,
                color = when {
                    !enabled -> colors.onSurface.copy(alpha = .38f)
                    mode == chosen -> colors.primary
                    else -> colors.onSurfaceVariant
                },
                softWrap = false,
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
    TextRoom(Modifier.padding(horizontal = gutter)) { room ->
        if (room >= 150.dp) {
            Row(Modifier.selectableGroup(), Arrangement.spacedBy(4.dp)) {
                for (mode in InspectionMode.entries) option(mode, Modifier.weight(1f))
            }
        } else {
            Column(Modifier.selectableGroup()) {
                for (mode in InspectionMode.entries) option(mode, Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun FieldView(inspection: Inspection, retry: () -> Unit, wholeFrame: () -> Unit) {
    val outcome = inspection.outcome
    val field = inspection.field
    if (outcome is Outcome.Failed) {
        Message(outcome.title, outcome.reason) {
            if (outcome.canRetry) Button(retry) { Text("Try again") }
            OutlinedButton(wholeFrame) { Text("Show the whole photo") }
        }
    } else if (field != null) {
        Image(
            field.image,
            "${field.label}, ${field.recipe.label}",
            Modifier.fillMaxSize(),
            contentScale = ContentScale.Fit,
            // Smoothing would blur the very crystals that this is about.
            filterQuality = FilterQuality.None,
        )
    } else {
        Message("Developing ${inspection.label.lowercase()}…", "The finished scan is still in Frame.") {
            CircularProgressIndicator()
        }
    }
}

@Composable
private fun InspectionCaption(inspection: Inspection) {
    val (title, detail) = inspectionCaption(inspection)
    Box(Modifier.fillMaxWidth()) {
        if (inspection.outcome == Outcome.Waiting && inspection.field != null) {
            LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), trackColor = Color.Transparent)
        }
        Column(
            Modifier
                .padding(horizontal = gutter, vertical = 8.dp)
                .semantics(mergeDescendants = true) {
                    // Without a field on screen, the message in its place already announces what is going on.
                    if (inspection.field != null && inspection.outcome !is Outcome.Failed) {
                        liveRegion = LiveRegionMode.Polite
                    }
                },
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(
                detail,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** The title and the detail below the field. An older field on screen is never named after the next one. */
private fun inspectionCaption(inspection: Inspection): Pair<String, String> {
    val label = inspection.label
    val field = inspection.field
    val place = with(inspection.loupe.region) { "$width × $height pixels at $left, $top" }
    return when (inspection.outcome) {
        is Outcome.Failed -> label to "Not shown"
        Outcome.Ready -> label to "${inspection.recipe.look.label}   ·   $place"
        Outcome.Waiting -> "Developing ${label.lowercase()}…" to when {
            field == null -> place
            field.label == label -> "Still showing the last one"
            else -> "Still showing ${field.label.lowercase()}"
        }
    }
}

/** The whole photo with a frame around what the [loupe] shows. Tapping or dragging moves it there. */
@Composable
private fun Overview(photo: ImageBitmap, loupe: Loupe, moveTo: (Float, Float) -> Unit, modifier: Modifier) {
    val accent = MaterialTheme.colorScheme.primary
    val marker = loupe.marker
    val across = ((marker.left + marker.right) * 50).roundToInt()
    val down = ((marker.top + marker.bottom) * 50).roundToInt()
    fun move(point: Offset, area: IntSize) {
        val place = fitted(photo, area.toSize())
        moveTo((point.x - place.left) / place.width, (point.y - place.top) / place.height)
    }
    Canvas(
        modifier
            .height(touchSide * 3) // As high as the step pad beside it.
            .semantics { contentDescription = "Overview. The part shown is $across% across and $down% down." }
            .pointerInput(photo, moveTo) { detectTapGestures { move(it, size) } }
            .pointerInput(photo, moveTo) { detectDragGestures { change, _ -> move(change.position, size) } },
    ) {
        val place = fitted(photo, size)
        drawImage(
            photo,
            dstOffset = IntOffset(place.left.roundToInt(), place.top.roundToInt()),
            dstSize = IntSize(
                place.width.roundToInt().coerceAtLeast(1),
                place.height.roundToInt().coerceAtLeast(1),
            ),
        )
        // The line runs around the part, so that what is inside stays visible however small it is.
        val line = 2.dp.toPx()
        val part = Rect(
            place.left + marker.left * place.width,
            place.top + marker.top * place.height,
            place.left + marker.right * place.width,
            place.top + marker.bottom * place.height,
        ).inflate(line / 2)
        drawRect(Color.Black, part.topLeft, part.size, style = Stroke(line * 2)) // For bright photos.
        drawRect(accent, part.topLeft, part.size, style = Stroke(line))
    }
}

private fun fitted(photo: ImageBitmap, area: Size) =
    fittedRect(Size(photo.width.toFloat(), photo.height.toFloat()), area)

@Composable
private fun StepPad(loupe: Loupe, step: (Direction) -> Unit) {
    // The chevron points down.
    val arrow: @Composable (Direction, Float) -> Unit = { direction, turn ->
        OutlinedIconButton(
            { step(direction) },
            Modifier.size(touchSide),
            enabled = loupe.canStep(direction),
        ) {
            Icon(chevron, "Move ${direction.name.lowercase()}", Modifier.rotate(turn))
        }
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        arrow(Direction.Up, 180f)
        Row(horizontalArrangement = Arrangement.spacedBy(touchSide)) {
            arrow(Direction.Left, 90f)
            arrow(Direction.Right, 270f)
        }
        arrow(Direction.Down, 0f)
    }
}
