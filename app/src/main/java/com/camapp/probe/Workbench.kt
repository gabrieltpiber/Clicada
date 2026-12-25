package com.camapp.probe

import android.content.ActivityNotFoundException
import android.content.res.Configuration.ORIENTATION_LANDSCAPE
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/**
 * A title, the work itself, and below or beside it a [caption] and controls that scroll. The caption
 * stays put below the work, but scrolls along beside it, where there is little height to share.
 */
@Composable
internal fun Workbench(
    title: String,
    back: () -> Unit,
    content: @Composable (Modifier) -> Unit,
    caption: @Composable () -> Unit = {},
    controls: @Composable ColumnScope.() -> Unit,
) {
    val panel: @Composable (Modifier, Boolean) -> Unit = { modifier, pinned ->
        Column(modifier) {
            if (pinned) caption()
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(top = 8.dp, bottom = 12.dp),
                Arrangement.spacedBy(8.dp),
            ) {
                if (!pinned) caption()
                controls()
            }
        }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        ScreenHeader(title, back)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            if (LocalConfiguration.current.orientation == ORIENTATION_LANDSCAPE) {
                Row(Modifier.fillMaxSize()) {
                    content(Modifier.weight(1f).fillMaxHeight())
                    panel(Modifier.width(320.dp).fillMaxHeight(), false)
                }
            } else {
                // Large text makes the controls scroll instead of squeezing out the photo.
                val tallest = maxHeight * .6f
                Column(Modifier.fillMaxSize()) {
                    content(Modifier.weight(1f).fillMaxWidth())
                    panel(Modifier.fillMaxWidth().heightIn(max = tallest), true)
                }
            }
        }
    }
}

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
