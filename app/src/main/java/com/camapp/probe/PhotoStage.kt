package com.camapp.probe

import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.times
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** A double tap goes this close. */
private const val CLOSER = 2.5f

/** Any closer shows only the pixels of the preview. */
private const val CLOSEST = 8f

/** Where [photo] lies in [area] when it is as large as possible with all of it visible. */
internal fun fittedRect(photo: Size, area: Size): Rect {
    val size = photo * ContentScale.Fit.computeScaleFactor(photo, area)
    return Rect(area.center - size.center, size)
}

/**
 * How close the screen looks at a photo. It keeps its place when the photo is developed again, so the
 * same detail can be compared. Positions are in pixels of the stage that the photo is fitted to.
 */
@Stable
internal class Zoom(private val scope: CoroutineScope) {
    var scale by mutableFloatStateOf(1f)
        private set

    /** How far the middle of the photo is from the middle of the stage. */
    var offset by mutableStateOf(Offset.Zero)
        private set
    val zoomed by derivedStateOf { scale > 1f }

    /** The point of the photo in the middle of the stage, from 0 to 1 across and down. */
    val focus: Offset
        get() = if (!zoomed) Offset(.5f, .5f)
        else Offset(.5f - offset.x / (fitted.width * scale), .5f - offset.y / (fitted.height * scale))

    private var stage = Size.Zero
    private var fitted = Size.Zero
    private var glide: Job? = null

    /** Call when the [stage] changes size, as it does when controls open. */
    fun fit(photo: Size, stage: Size) {
        this.stage = stage
        fitted = fittedRect(photo, stage).size
        offset = within(offset, scale)
    }

    /** Follows two fingers around [center], or one that only moves the photo by [pan]. */
    fun pinch(center: Offset, pan: Offset, factor: Float) {
        glide?.cancel()
        val next = (scale * factor).coerceIn(1f, CLOSEST)
        offset = within(around(center, next) + pan, next)
        scale = next
    }

    /** Goes closer to [point], or back to the whole photo. */
    fun toggle(point: Offset = stage.center) = if (zoomed) reset() else glideTo(CLOSER, point)

    fun reset() = glideTo(1f, stage.center)

    private fun glideTo(target: Float, point: Offset) {
        val from = scale
        val start = offset
        val end = around(point, target)
        glide?.cancel()
        glide = scope.launch {
            animate(0f, 1f, animationSpec = tween(200, easing = LinearOutSlowInEasing)) { progress, _ ->
                // Written so that it ends on exactly the target.
                scale = from * (1 - progress) + target * progress
                offset = within(lerp(start, end, progress), scale)
            }
        }
    }

    /** The offset at the scale [next] that keeps in place whatever is at [point] now. */
    private fun around(point: Offset, next: Float): Offset {
        val fromCenter = point - stage.center
        return fromCenter - (fromCenter - offset) * (next / scale)
    }

    /** Keeps the photo from leaving the stage further than it has to. */
    private fun within(offset: Offset, scale: Float): Offset {
        val x = ((fitted.width * scale - stage.width) / 2).coerceAtLeast(0f)
        val y = ((fitted.height * scale - stage.height) / 2).coerceAtLeast(0f)
        return Offset(offset.x.coerceIn(-x, x), offset.y.coerceIn(-y, y))
    }
}

/** Starts over for another [subject]. */
@Composable
internal fun rememberZoom(subject: Any): Zoom {
    val scope = rememberCoroutineScope()
    return remember(subject) { Zoom(scope) }
}

@Composable
internal fun ZoomablePhoto(photo: ImageBitmap, description: String, zoom: Zoom, modifier: Modifier = Modifier) {
    val size = Size(photo.width.toFloat(), photo.height.toFloat())
    val zoomed = zoom.zoomed
    Image(
        photo,
        description,
        modifier
            .clipToBounds()
            .onSizeChanged { zoom.fit(size, it.toSize()) }
            .semantics {
                val action = if (zoomed) "Show the whole photo" else "Zoom in"
                customActions = listOf(CustomAccessibilityAction(action) { zoom.toggle(); true })
            }
            .pointerInput(zoom) { detectTapGestures(onDoubleTap = { zoom.toggle(it) }) }
            .pointerInput(zoom) {
                detectTransformGestures { center, pan, factor, _ -> zoom.pinch(center, pan, factor) }
            }
            .graphicsLayer {
                scaleX = zoom.scale
                scaleY = zoom.scale
                translationX = zoom.offset.x
                translationY = zoom.offset.y
            },
    )
}

/**
 * Says what is on screen and what is on its way, beside the photo rather than over it, and how far that is.
 * [compared] is the film that the photo is compared with, if any. Without [compare] it can't be. There is
 * always room for the longest words, so the photo stays put when they change. Only very large text goes
 * without, as the controls then take all the height they can get anyway.
 */
@Composable
internal fun PhotoCaption(
    frame: Frame,
    compared: Recipe?,
    compare: (() -> Unit)?,
    zoom: Zoom,
) {
    val (title, detail) = caption(frame, compared)
    // Without the percentage, or each band would be announced. The progress bar can be asked for it.
    val spoken = caption(frame, compared, withProgress = false).first
    val titleStyle = MaterialTheme.typography.titleSmall
    val detailStyle = MaterialTheme.typography.bodySmall
    val twoLinesEach = with(LocalDensity.current) {
        (titleStyle.lineHeight.toDp() + detailStyle.lineHeight.toDp()) * 2
    }
    val words: @Composable (Modifier, Dp) -> Unit = { modifier, reserved ->
        Column(
            modifier
                .padding(vertical = 4.dp)
                .heightIn(min = reserved)
                .semantics(mergeDescendants = true) {
                    // Without a photo, the message in its place already announces what is going on.
                    if (frame.shown != null) liveRegion = LiveRegionMode.Polite
                },
            Arrangement.Center,
        ) {
            Text(title, Modifier.clearAndSetSemantics { text = AnnotatedString(spoken) }, style = titleStyle)
            Text(
                detail,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = detailStyle,
            )
        }
    }
    val buttons: @Composable () -> Unit = {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (frame.shown != null && zoom.zoomed) {
                AssistChip(
                    zoom::reset,
                    label = { Text("Fit", Modifier.semantics { contentDescription = "Show the whole photo" }) },
                )
            }
            CompareChip(
                compared != null,
                enabled = compare != null && (compared != null || frame.recipe.film),
                label = "Compare",
                description = "Compare with Neutral",
                compare = { compare?.invoke() },
            )
        }
    }
    Box(Modifier.fillMaxWidth()) {
        val scan = frame.scan
        if (frame.shown != null && scan is Scan.Developing) {
            val progress = scan.progress
            val bar = Modifier.fillMaxWidth().height(2.dp)
            if (progress == null) {
                LinearProgressIndicator(bar, trackColor = Color.Transparent)
            } else {
                LinearProgressIndicator(
                    { progress.fraction },
                    bar,
                    trackColor = Color.Transparent,
                    drawStopIndicator = {},
                )
            }
        }
        TextRoom(Modifier.padding(start = gutter, end = 8.dp)) { room ->
            if (room >= 300.dp) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    words(Modifier.weight(1f), twoLinesEach)
                    buttons()
                }
            } else {
                Column {
                    words(Modifier.fillMaxWidth(), if (room >= 200.dp) twoLinesEach else 0.dp)
                    buttons()
                }
            }
        }
    }
}

@Composable
internal fun CompareChip(
    comparing: Boolean,
    enabled: Boolean,
    label: String,
    description: String,
    compare: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    FilterChip(
        selected = comparing,
        onClick = compare,
        label = { Text(label, Modifier.semantics { contentDescription = description }) },
        enabled = enabled,
        colors = FilterChipDefaults.filterChipColors(
            labelColor = colors.onSurface,
            selectedContainerColor = colors.primary,
            selectedLabelColor = colors.onPrimary,
        ),
    )
}

/** The title and the detail of a [PhotoCaption]. [withProgress], the title says how far a render is. */
internal fun caption(frame: Frame, compared: Recipe?, withProgress: Boolean = true): Pair<String, String> {
    val next = frame.recipe.label
    val scan = frame.scan
    val progress = if (withProgress) (scan as? Scan.Developing)?.progress else null
    val soFar = progress?.let { " ${it.percent}%" }.orEmpty()
    val shown = frame.shown ?: return next to if (scan is Scan.Failed) "Couldn't develop" else "Not developed yet"
    val current = shown.recipe.label
    return when {
        scan !is Scan.Developing ->
            current to (compared?.let { "Comparing with ${it.label}" } ?: "${shown.width} × ${shown.height}")
        // Other numbers for the same adjustments, which the label doesn't tell apart.
        next == current -> "Developing changes…$soFar" to "Still showing the last one"
        else -> "Developing $next…$soFar" to "Still showing $current"
    }
}
