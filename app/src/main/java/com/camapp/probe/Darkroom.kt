package com.camapp.probe

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Configuration.ORIENTATION_LANDSCAPE
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.camapp.probe.Negatives.Negative

/** Browses the private originals and opens one at a time. Needs no camera access. */
@Composable
internal fun Darkroom(model: DarkroomModel, close: () -> Unit) {
    // Kept here so the roll is where it was after closing a frame.
    val scroll = rememberLazyListState()
    val frame = model.frame
    // Not an effect's onDispose, because rotation would run that too.
    val leave = {
        model.closeFrame() // One may still be about to open.
        close()
    }
    BackHandler { if (frame == null) leave() else model.closeFrame() }
    if (frame == null) Roll(model, scroll, leave) else OpenFrame(model, frame)
}

@Composable
private fun Roll(model: DarkroomModel, scroll: LazyListState, close: () -> Unit) {
    LaunchedEffect(model) { model.refresh() }
    val picker = rememberLauncherForActivityResult(OpenLocalDocument) { uri ->
        if (uri != null) model.importDng(uri)
    }
    Workbench("Darkroom", close,
        content = { modifier ->
            val roll = model.roll
            if (roll != null && roll.isEmpty()) {
                Message("No photos yet", "Take one with the camera, or import a DNG from this phone.", modifier)
            } else {
                LazyColumn(modifier, scroll) {
                    // Without keys, a new import shows up at the top instead of above the scrolled view.
                    items(roll.orEmpty()) { negative -> RollEntry(negative) { model.develop(negative) } }
                }
            }
        },
        controls = {
            StatusLine(
                model.status,
                hint = "Originals live only in CamApp and are deleted if you uninstall it. Export the ones you want to keep.",
            )
            Button(
                { picker.launchOr(arrayOf("*/*"), model::pickerMissing) },
                Modifier.padding(horizontal = gutter).fillMaxWidth(),
                enabled = !model.busy,
            ) { Text("Import DNG") }
        })
}

@Composable
private fun RollEntry(negative: Negative, open: () -> Unit) {
    val source = if (negative.imported) "Imported" else "Captured"
    ListItem(
        headlineContent = { Text(negative.label) },
        supportingContent = { Text("$source   ·   ${negative.megabytes}") },
        modifier = Modifier.clickable(onClickLabel = "Open", onClick = open),
    )
}

@Composable
private fun OpenFrame(model: DarkroomModel, frame: Frame) {
    val negative = frame.negative
    val zoom = rememberZoom(negative.file)
    var opened by rememberSaveable { mutableStateOf<Parameter?>(null) }
    // While the photo is Neutral for comparison, the controls stay with the film that they change.
    val recipe = model.compared ?: frame.recipe
    // Only film can be adjusted. The panel comes back with the next one.
    val parameter = opened.takeIf { recipe.film }
    // Goes before the darkroom's own handler, which closes the photo.
    BackHandler(enabled = parameter != null) { opened = null }
    Workbench(negative.label, model::closeFrame,
        content = { modifier ->
            Box(modifier.background(Color.Black), Alignment.Center) {
                ScanView(frame, zoom) { model.develop(negative, it) }
            }
        },
        caption = { PhotoCaption(frame, model.compared, model::compare, zoom) },
        controls = {
            DevelopControls(model, recipe, parameter) { opened = it }
            model.unremembered?.let { StatusText(it.text, it.failed, MaterialTheme.typography.bodySmall) }
            StatusLine(
                model.status,
                hint = "The ${negative.megabytes} DNG keeps its metadata and any location.",
                style = MaterialTheme.typography.bodySmall,
            )
            FrameActions(model, frame)
        })
}

/** The photo to look at can come from an earlier recipe, and then [PhotoCaption] says so. */
@Composable
private fun ScanView(frame: Frame, zoom: Zoom, develop: (Recipe) -> Unit) {
    val recipe = frame.recipe
    val shown = frame.shown
    val scan = frame.scan
    if (scan is Scan.Failed) {
        Message("Couldn't develop this photo", "${scan.reason} The original is still here.") {
            recipe.simpler?.let { simpler ->
                Button({ develop(simpler) }) {
                    Text(if (recipe.grain) "Develop without grain" else "Develop ${simpler.label}")
                }
            }
            OutlinedButton({ develop(recipe) }) { Text("Try again") }
        }
    } else if (shown != null) {
        val description = "${shown.recipe.label} render of ${frame.negative.label}"
        ZoomablePhoto(shown.preview, description, zoom, Modifier.fillMaxSize())
    } else {
        Message(
            "Developing ${recipe.label}…",
            if (recipe.grain) "This can take minutes. Turn grain off or close the photo to stop."
            else "You can export the original while you wait.",
        ) { CircularProgressIndicator() }
    }
}

/** Saves the photo on screen, or a copy of its original. */
@Composable
private fun FrameActions(model: DarkroomModel, frame: Frame) {
    val negative = frame.negative
    // Not an older photo that is still on screen, nor the Neutral that a film is only compared with.
    val ready = (frame.scan as? Scan.Ready).takeUnless { model.comparing }
    val export = rememberLauncherForActivityResult(CreateDocument("image/x-adobe-dng")) { uri ->
        if (uri != null) model.exportOriginal(negative, uri)
    }
    val save: @Composable (Modifier) -> Unit = { modifier ->
        Button(
            { if (ready != null) model.saveJpeg(negative, ready) },
            modifier,
            enabled = ready != null && !model.busy,
            contentPadding = tightPadding,
        ) { Text("Save JPEG") }
    }
    val exportOriginal: @Composable (Modifier) -> Unit = { modifier ->
        OutlinedButton(
            { export.launchOr(negative.file.name, model::pickerMissing) },
            modifier,
            enabled = !model.busy,
            contentPadding = tightPadding,
        ) { Text("Export DNG") }
    }
    TextRoom(Modifier.padding(horizontal = gutter)) { room ->
        if (room >= 240.dp) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                save(Modifier.weight(1f))
                exportOriginal(Modifier.weight(1f))
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                save(Modifier.fillMaxWidth())
                exportOriginal(Modifier.fillMaxWidth())
            }
        }
    }
}

/**
 * A title, the work itself, and below or beside it a [caption] and controls that scroll. The caption
 * stays put below the work, but scrolls along beside it, where there is little height to share.
 */
@Composable
private fun Workbench(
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
private fun StatusLine(status: Status?, hint: String, style: TextStyle = MaterialTheme.typography.bodyMedium) {
    StatusText(status?.text ?: hint, failed = status is Notice && status.failed, style)
}

@Composable
private fun StatusText(text: String, failed: Boolean, style: TextStyle) {
    Text(
        text,
        Modifier.padding(horizontal = gutter).semantics { liveRegion = LiveRegionMode.Polite },
        color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        style = style,
    )
}

@Composable
private fun Message(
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

/** Offers only files on this phone. Providers label DNGs inconsistently, so any type can be picked. */
private object OpenLocalDocument : OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

private fun <I> ActivityResultLauncher<I>.launchOr(input: I, missing: () -> Unit) {
    try {
        launch(input)
    } catch (_: ActivityNotFoundException) {
        missing()
    }
}

private val Negative.megabytes get() = "%.1f MB".format(size / 1e6)
