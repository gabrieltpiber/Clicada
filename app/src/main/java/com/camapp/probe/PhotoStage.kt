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
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** A double tap goes this close. */
private const val CLOSER = 2.5f

/** Any closer shows only the pixels of the preview. */
private const val CLOSEST = 8f

/** Around a print, so that its edge shows even where the photo is black. */
internal val printEdge = Color.White.copy(alpha = .16f)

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

    /** Call when the [stage] changes size, as it does when controls open, or the [photo] its shape. */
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
    var stage by remember { mutableStateOf(Size.Zero) }
    val zoomed = zoom.zoomed
    // Another camera body crops the photo to another shape, on a stage as large as before. Without a stage yet, the
    // zoom has to keep its place, as it can be from before a closer look.
    LaunchedEffect(zoom, size, stage) { if (stage != Size.Zero) zoom.fit(size, stage) }
    Image(
        photo,
        description,
        modifier
            .clipToBounds()
            .onSizeChanged { stage = it.toSize() }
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
            }
            .drawWithContent {
                drawContent()
                val line = 1.dp.toPx() / zoom.scale // As thin however close the photo is.
                val print = fittedRect(size, this.size).deflate(line / 2)
                drawRect(printEdge, print.topLeft, print.size, style = Stroke(line))
            },
    )
}

/**
 * Says what is on screen and what is on its way, beside the photo rather than over it, and how far that is.
 * [compared] is the recipe of the print while the photo shows something else for comparison: the original if this is
 * [comparingOriginal], or else Neutral. Without [compare] it can't be compared with Neutral. The words always get the
 * same height, so the photo stays put when they change, and the longest are cut short. Only large text goes without
 * that, as it has to wrap.
 */
@Composable
internal fun PhotoCaption(
    frame: Frame,
    compared: Recipe?,
    comparingOriginal: Boolean,
    compare: (() -> Unit)?,
    zoom: Zoom,
) {
    val (title, detail) = caption(frame, compared, comparingOriginal = comparingOriginal)
    // Without the percentage, or each band would be announced. The progress bar can be asked for it.
    val spoken = caption(frame, compared, withProgress = false, comparingOriginal).first
    val titleStyle = MaterialTheme.typography.titleSmall
    val detailStyle = MaterialTheme.typography.bodySmall
    val threeLines = with(LocalDensity.current) { titleStyle.lineHeight.toDp() + detailStyle.lineHeight.toDp() * 2 }
    val words: @Composable (Modifier, Boolean) -> Unit = { modifier, steady ->
        Column(
            modifier
                .padding(vertical = 4.dp)
                .heightIn(min = if (steady) threeLines else 0.dp)
                .semantics(mergeDescendants = true) {
                    // Without a photo, the message in its place already announces what is going on.
                    if (frame.shown != null) liveRegion = LiveRegionMode.Polite
                },
            Arrangement.Center,
        ) {
            Text(
                title,
                Modifier.clearAndSetSemantics { text = AnnotatedString(spoken) },
                // How far a render is comes last.
                overflow = if (steady) TextOverflow.MiddleEllipsis else TextOverflow.Clip,
                maxLines = if (steady) 1 else Int.MAX_VALUE,
                style = titleStyle,
            )
            Text(
                detail,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                overflow = TextOverflow.Ellipsis,
                maxLines = if (steady) 2 else Int.MAX_VALUE,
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
                comparing = compared != null && !comparingOriginal,
                enabled = compare != null && (compared ?: frame.recipe).film,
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
            if (room >= 280.dp) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    words(Modifier.weight(1f), true)
                    buttons()
                }
            } else {
                Column {
                    words(Modifier.fillMaxWidth(), false)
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

/**
 * The title and the detail of a [PhotoCaption]. [withProgress], the title says how far a render is. The original
 * says that it is one, as it can have the same label as the print. Only where a Neutral photo is compared with a film
 * can the recipes alone not tell whether that is [comparingOriginal].
 */
internal fun caption(
    frame: Frame,
    compared: Recipe?,
    withProgress: Boolean = true,
    comparingOriginal: Boolean = compared != null && (frame.recipe.film || !compared.film),
): Pair<String, String> {
    val print = compared.takeIf { comparingOriginal }
    val next = frame.recipe.label + if (print != null) " as shot" else ""
    val scan = frame.scan
    val progress = if (withProgress) (scan as? Scan.Developing)?.progress else null
    val soFar = progress?.let { " ${it.percent}%" }.orEmpty()
    val shown = frame.shown ?: return next to if (scan is Scan.Failed) "Couldn't develop" else "Not developed yet"
    val current = shown.recipe.label
    return when {
        print != null && scan !is Scan.Developing -> {
            // Next to Neutral, the name of the film would read like the other comparison.
            val named = print.label != current && frame.recipe.film
            next to if (named) "Comparing with ${print.label}" else "Comparing with your edit"
        }
        print != null -> "Developing $next…$soFar" to
            if (frame.recipe.label == current) "Still showing the last one" else "Still showing $current"
        scan !is Scan.Developing ->
            current to (compared?.let { "Comparing with ${it.label}" } ?: "${shown.width} × ${shown.height}")
        // Other numbers for the same adjustments, which the label doesn't tell apart.
        next == current -> "Developing changes…$soFar" to "Still showing the last one"
        else -> "Developing $next…$soFar" to "Still showing $current"
    }
}
