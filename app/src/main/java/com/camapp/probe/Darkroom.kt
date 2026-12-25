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
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
        model.dismissNotice()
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
    Workbench(model, "Darkroom", close,
        hint = "Originals live only in CamApp and are deleted if you uninstall it. Export the ones you want to keep.",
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
        actions = {
            Button(
                { picker.launchOr(arrayOf("*/*"), model::pickerMissing) },
                Modifier.fillMaxWidth(),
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
    val ready = frame.scan as? Scan.Ready
    val export = rememberLauncherForActivityResult(CreateDocument("image/x-adobe-dng")) { uri ->
        if (uri != null) model.exportOriginal(negative, uri)
    }
    Workbench(model, negative.label, model::closeFrame,
        hint = listOfNotNull(
            ready?.let { "Neutral render, ${it.width} × ${it.height}." },
            "An exported original keeps all its metadata, which can include location.",
        ).joinToString(" "),
        content = { modifier ->
            Box(modifier.background(Color.Black), Alignment.Center) { ScanView(frame) { model.develop(negative) } }
        },
        actions = {
            Button(
                { if (ready != null) model.saveJpeg(negative, ready) },
                Modifier.fillMaxWidth(),
                enabled = ready != null && !model.busy,
            ) { Text("Save JPEG") }
            OutlinedButton(
                { export.launchOr(negative.file.name, model::pickerMissing) },
                Modifier.fillMaxWidth(),
                enabled = !model.busy,
            ) { Text("Export original   ·   ${negative.megabytes}") }
        })
}

@Composable
private fun ScanView(frame: Frame, retry: () -> Unit) {
    when (val scan = frame.scan) {
        Scan.Developing -> Message("Developing…", "You can export the original while you wait.") {
            CircularProgressIndicator()
        }
        is Scan.Ready -> Image(scan.preview, "Neutral render of ${frame.negative.label}", Modifier.fillMaxSize())
        is Scan.Failed -> Message("Couldn't develop this photo", "${scan.reason} The original is still here.") {
            OutlinedButton(retry) { Text("Try again") }
        }
    }
}

/** A title, the work itself, and below or beside it a status line with the actions. */
@Composable
private fun Workbench(
    model: DarkroomModel,
    title: String,
    back: () -> Unit,
    hint: String,
    content: @Composable (Modifier) -> Unit,
    actions: @Composable ColumnScope.() -> Unit,
) {
    val controls: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
            StatusLine(model.status, hint)
            actions()
        }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        ScreenHeader(title, back)
        if (LocalConfiguration.current.orientation == ORIENTATION_LANDSCAPE) {
            Row(Modifier.weight(1f)) {
                content(Modifier.weight(1f).fillMaxHeight())
                controls(Modifier.width(280.dp).fillMaxHeight().verticalScroll(rememberScrollState()))
            }
        } else {
            content(Modifier.weight(1f).fillMaxWidth())
            controls(Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun StatusLine(status: Status?, hint: String) {
    val failed = status is Notice && status.failed
    Text(
        status?.text ?: hint,
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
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
