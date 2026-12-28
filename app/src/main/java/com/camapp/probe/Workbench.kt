package com.camapp.probe

import android.content.ActivityNotFoundException
import android.content.res.Configuration.ORIENTATION_LANDSCAPE
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

private const val LARGE_TEXT = 1.3f

/** The dark of the room, with a red light above it. */
internal fun Modifier.safelight(): Modifier = drawWithCache {
    val reach = (size.width * .9f).coerceAtLeast(1f)
    val lamp = Offset(size.width / 2, 0f)
    val glow = Brush.radialGradient(listOf(TactilePalette.darkroomGlow, Color.Transparent), lamp, reach)
    onDrawBehind {
        drawRect(TactilePalette.darkroomBg)
        // How far down it reaches is up to the height.
        scale(1f, size.height * .6f / reach, lamp) { drawCircle(glow, reach, lamp) }
    }
}

/** A [title] and a line below it, and at the other end the [actions] and a key that leads [back]. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DarkroomHeader(
    title: String,
    detail: String?,
    back: String,
    leave: () -> Unit,
    actions: @Composable RowScope.() -> Unit,
) {
    // Large text moves the keys to a row of their own.
    FlowRow(
        Modifier.fillMaxWidth().padding(start = gutter, top = 4.dp, end = 12.dp, bottom = 4.dp),
        Arrangement.SpaceBetween,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.semantics(mergeDescendants = true) { heading() }) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            if (detail != null) {
                Text(
                    detail,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            actions()
            DarkroomKey(back, leave, Modifier.padding(start = 4.dp))
        }
    }
}

/** A key with a [label], and whatever is to follow that. It is lit while [pressed], or if what it is for was [changed]. */
@Composable
internal fun DarkroomKey(
    label: String,
    press: () -> Unit,
    modifier: Modifier = Modifier,
    pressed: Boolean = false,
    enabled: Boolean = true,
    changed: Boolean = false,
    trailing: @Composable (Color) -> Unit = {},
) {
    val color = if (pressed || changed) TactilePalette.orangeGlow else TactilePalette.paper
    TactileKey(press, modifier.heightIn(min = 48.dp), pressed, enabled, darkroom = true) {
        Row(
            Modifier.align(Alignment.Center).padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, color = color, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelLarge)
            trailing(color)
        }
    }
}

/** A title, the work itself, and what a [Bench] has below or beside that. */
@Composable
internal fun Workbench(
    title: String,
    back: () -> Unit,
    content: @Composable (Modifier) -> Unit,
    caption: @Composable () -> Unit = {},
    controls: @Composable ColumnScope.() -> Unit,
) {
    Box(Modifier.fillMaxSize().safelight().safeDrawingPadding()) {
        Bench({ ScreenHeader(title, back) }, content, caption, controls = controls)
    }
}

/**
 * The work, and below it a [caption], controls that scroll and [actions] that stay put. There is little height to
 * share when the phone lies on its side. Then all of that and the [header] are beside the work, the caption scrolls
 * along, and with large text so does the rest. Otherwise all that is below the work takes up to [share] of the height.
 *
 * Controls below the work fade out where they go on. Those beside it do so only if [fadeBeside] says so.
 */
@Composable
internal fun Bench(
    header: @Composable () -> Unit,
    content: @Composable (Modifier) -> Unit,
    caption: @Composable () -> Unit,
    actions: @Composable () -> Unit = {},
    share: Float = .6f,
    fadeBeside: Boolean = false,
    controls: @Composable ColumnScope.() -> Unit,
) {
    val scrolling = rememberScrollState()
    if (isLandscape()) {
        val pinned = !isLargeText()
        Row(Modifier.fillMaxSize()) {
            content(Modifier.weight(1f).fillMaxHeight())
            Column(Modifier.width(320.dp).fillMaxHeight()) {
                if (pinned) header()
                Column(
                    Modifier
                        .weight(1f)
                        .then(if (fadeBeside) Modifier.fadeToMore(scrolling) else Modifier)
                        .verticalScroll(scrolling)
                        .padding(bottom = 8.dp),
                    Arrangement.spacedBy(8.dp),
                ) {
                    if (!pinned) header()
                    caption()
                    controls()
                    if (!pinned) actions()
                }
                if (pinned) actions()
            }
        }
    } else {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // Large text makes the controls scroll instead of squeezing out the photo.
            val tallest = maxHeight * share
            Column(Modifier.fillMaxSize()) {
                header()
                content(Modifier.weight(1f).fillMaxWidth())
                Column(Modifier.fillMaxWidth().heightIn(max = tallest)) {
                    caption()
                    Column(
                        Modifier
                            .weight(1f, fill = false)
                            .fadeToMore(scrolling)
                            .verticalScroll(scrolling)
                            .padding(top = 4.dp, bottom = 8.dp),
                        Arrangement.spacedBy(8.dp),
                        content = controls,
                    )
                    actions()
                }
            }
        }
    }
}

/** Has the lower edge go dark for as long as there is more below it. */
private fun Modifier.fadeToMore(scrolling: ScrollState): Modifier = drawWithCache {
    val top = (size.height - 24.dp.toPx()).coerceAtLeast(0f)
    val fade = Brush.verticalGradient(listOf(Color.Transparent, TactilePalette.darkroomBg), top, size.height)
    onDrawWithContent {
        drawContent()
        // Only read here, so that scrolling draws this again but keeps the brush.
        if (scrolling.canScrollForward) drawRect(fade, Offset(0f, top), Size(size.width, size.height - top))
    }
}

@Composable
internal fun isLandscape(): Boolean = LocalConfiguration.current.orientation == ORIENTATION_LANDSCAPE

/** Whether text is too large for controls next to the work to stay put. */
@Composable
internal fun isLargeText(): Boolean = LocalDensity.current.fontScale > LARGE_TEXT

@Composable
internal fun StatusLine(status: Status?, hint: String, style: TextStyle = MaterialTheme.typography.bodyMedium) {
    StatusText(status?.text ?: hint, failed = status is Notice && status.failed, style)
}

@Composable
internal fun StatusText(text: String, failed: Boolean, style: TextStyle) {
    Text(
        text,
        Modifier.padding(horizontal = gutter).semantics { liveRegion = LiveRegionMode.Polite },
        color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        style = style,
    )
}

@Composable
internal fun Message(
    title: String,
    detail: String,
    modifier: Modifier = Modifier,
    extra: @Composable () -> Unit = {},
) {
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(24.dp),
        Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        Alignment.CenterHorizontally,
    ) {
        Column(
            Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            Arrangement.spacedBy(4.dp),
            Alignment.CenterHorizontally,
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                detail,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        extra()
    }
}

/** Runs [missing] if this phone has no app for it. */
internal fun <I> ActivityResultLauncher<I>.launchOr(input: I, missing: () -> Unit) {
    try {
        launch(input)
    } catch (_: ActivityNotFoundException) {
        missing()
    }
}
