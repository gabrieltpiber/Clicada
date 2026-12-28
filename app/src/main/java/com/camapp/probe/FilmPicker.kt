package com.camapp.probe

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.camapp.probe.render.Look
import kotlinx.coroutines.flow.first

/** The first films and the plain scan, and then every other look on [offer][Look.offered]. */
internal val pickerLooks: List<Look> =
    listOf(Look.Tungsten, Look.NightCity, Look.Daylight, Look.Midnight, Look.Silver, Look.Neutral)
        .let { first -> first + (Look.entries.filter { it.offered } - first) }

/** What to expect of a look, in a few words. */
private val Look.summary: String
    get() = when (this) {
        Look.Tungsten -> "Warm light, red halos around lamps"
        Look.NightCity -> "Indigo shadows, amber lamps, wide glow"
        Look.Daylight -> "Natural colours, hardly any glow"
        Look.Midnight -> "Cool blue glow"
        Look.Silver -> "Black and white"
        Look.Neutral -> "Plain render without film"
        Look.Ochre -> "Golden sand, soft muted skies"
        Look.ThreeStrip -> "Rich, distinct primaries"
        Look.Portrait -> "Gentle highlights, warm skin"
        Look.BleachBypass -> "Muted colour, dense blacks"
        Look.Lagoon -> "Cyan shadows, warm faces"
        Look.Instant -> "Soft warm paper, lifted blacks"
        Look.Super16 -> "Earthy greens and reds, coarse grain"
        Look.BlackSun -> "Hard black and white through an orange filter, dark skies"
        Look.Ortho -> "Black and white, darker reds, lighter blues"
    }

/** How much of the looks before the chosen one stays in view when the row jumps to it. */
private val lookBack = 72.dp

/**
 * All looks in one row that scrolls, and a button that stays beside it and lists them with a summary.
 * The row only moves if the chosen one isn't all in view, and keeps some of the looks before it there.
 * If the chosen one is no longer on offer, none is selected and the row stays where it is.
 */
@Composable
internal fun FilmPicker(chosen: Look, choose: (Look) -> Unit) {
    val place = pickerLooks.indexOf(chosen).takeIf { it >= 0 }
    val strip = rememberLazyListState(initialFirstVisibleItemIndex = ((place ?: 0) - 1).coerceAtLeast(0))
    val before = with(LocalDensity.current) { lookBack.roundToPx() }
    var listing by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(place) {
        if (place == null) return@LaunchedEffect
        // There is nothing to go by before the first layout.
        val layout = snapshotFlow { strip.layoutInfo }.first { it.visibleItemsInfo.isNotEmpty() }
        val option = layout.visibleItemsInfo.find { it.index == place }
        if (option == null || option.offset < 0) {
            strip.animateScrollToItem(place, scrollOffset = -before)
        } else {
            val hidden = option.offset + option.size - (layout.viewportEndOffset - layout.afterContentPadding)
            if (hidden > 0) strip.animateScrollBy(hidden.toFloat())
        }
    }
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(end = gutter), verticalAlignment = Alignment.CenterVertically) {
        LazyRow(
            Modifier.weight(1f).selectableGroup(),
            strip,
            PaddingValues(start = gutter, end = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(pickerLooks) { look ->
                Option(look == chosen, { choose(look) }) {
                    Text(
                        look.label,
                        Modifier.padding(horizontal = 16.dp),
                        color = if (look == chosen) colors.primary else colors.onSurfaceVariant,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
        OutlinedButton(
            { listing = true },
            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.onSurface),
            contentPadding = tightPadding,
        ) { Text("All", Modifier.semantics { contentDescription = "All looks" }) }
    }
    if (listing) {
        LookList(chosen, dismiss = { listing = false }) {
            listing = false
            choose(it)
        }
    }
}

/**
 * Every look on offer with its summary. To leave height for them, the [title] shares a row with Close and
 * the [hint] scrolls with them.
 */
@Composable
internal fun LookList(
    chosen: Look,
    dismiss: () -> Unit,
    title: String = "Looks",
    hint: String? = null,
    choose: (Look) -> Unit,
) = Dialog(dismiss) {
    val colors = MaterialTheme.colorScheme
    Surface(
        Modifier.padding(vertical = 16.dp).widthIn(max = 480.dp).fillMaxWidth().semantics { paneTitle = title },
        shape = MaterialTheme.shapes.large,
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(Modifier.padding(horizontal = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    Modifier.weight(1f).padding(start = 12.dp).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                )
                TextButton(dismiss) { Text("Close") }
            }
            LazyColumn(
                Modifier.weight(1f, fill = false).selectableGroup(),
                contentPadding = PaddingValues(bottom = 8.dp),
            ) {
                if (hint != null) item {
                    Text(
                        hint,
                        Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
                        color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                items(pickerLooks) { look ->
                    Option(look == chosen, { choose(look) }, Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                            Text(
                                look.label,
                                color = if (look == chosen) colors.primary else colors.onSurface,
                                style = MaterialTheme.typography.labelLarge,
                            )
                            Text(
                                look.summary,
                                color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        }
    }
}
