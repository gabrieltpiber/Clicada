package com.camapp.probe

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.camapp.probe.render.Look

/** Browses the private originals and opens one at a time. Needs no camera access. */
@Composable
internal fun Darkroom(model: DarkroomModel, close: () -> Unit) {
    // Kept here so the roll is where it was after closing a frame.
    val scroll = rememberLazyGridState()
    val frame = model.frame
    // Not an effect's onDispose, because rotation would run that too.
    val leave = {
        close() // First, so that the queue knows of the camera before leaving lets it carry on.
        model.leaveRoll()
    }
    BackHandler { if (frame == null) leave() else model.closeFrame() }
    if (frame == null) Roll(model, scroll, leave) else OpenFrame(model, frame)
}

@Composable
private fun OpenFrame(model: DarkroomModel, frame: Frame) {
    val negative = frame.negative
    val zoom = rememberZoom(negative.file)
    val frames by model.queueFrames.collectAsState()
    val entry = frames?.find { it.original == negative.file }
    // Then the scan that the queue has made is all that is left.
    val missing = entry?.originalMissing == true
    var opened by rememberSaveable { mutableStateOf<Parameter?>(null) }
    val title = listOfNotNull(entry?.label, negative.label).joinToString("   ·   ")
    val inspection = model.inspector.view
    if (inspection != null) {
        Microscope(model, inspection, title)
        return
    }
    // While the photo is Neutral for comparison, the controls stay with the film that they change.
    val recipe = model.compared ?: frame.recipe
    // Only film can be adjusted. The panel comes back with the next one.
    val parameter = opened.takeIf { recipe.film }
    // Goes before the darkroom's own handler, which closes the photo.
    BackHandler(enabled = parameter != null) { opened = null }
    Workbench(title, model::closeFrame,
        content = { modifier ->
            Box(modifier.background(Color.Black), Alignment.Center) {
                ScanView(frame, missing, zoom) { model.develop(negative, it) }
            }
        },
        caption = {
            PhotoCaption(frame, model.compared, if (missing) null else model::compare, zoom)
        },
        controls = {
            // Stays enabled where a closer look isn't possible, as choosing one explains why.
            ModeBar(InspectionMode.Frame, enabled = frame.shown != null) {
                model.inspect(it, zoom.focus.x, zoom.focus.y)
            }
            if (!missing) DevelopControls(model, recipe, parameter) { opened = it }
            model.unremembered?.let { StatusText(it.text, it.failed, MaterialTheme.typography.bodySmall) }
            StatusLine(
                model.status,
                hint = if (missing) missingNote(savable = frame.scan is Scan.Ready)
                else "The ${negative.size.megabytes} DNG keeps its metadata and any location.",
                style = MaterialTheme.typography.bodySmall,
            )
            FrameActions(model, frame, missing)
        })
    model.replacement?.takeUnless { missing }?.let {
        ReplaceDialog(recipe.look, it.look, model::cancelReplacement, model::confirmReplacement)
    }
}

@Composable
private fun ReplaceDialog(old: Look, new: Look, dismiss: () -> Unit, replace: () -> Unit) = AlertDialog(
    onDismissRequest = dismiss,
    title = { Text("Switch to ${new.label}?") },
    text = { Text("You can no longer pick ${old.label}. If you switch, this photo can't go back to it.") },
    confirmButton = { TextButton(replace) { Text("Switch") } },
    dismissButton = { TextButton(dismiss) { Text("Cancel") } },
)

/** The photo to look at can come from an earlier recipe, and then [PhotoCaption] says so. */
@Composable
private fun ScanView(frame: Frame, missing: Boolean, zoom: Zoom, develop: (Recipe) -> Unit) {
    val recipe = frame.recipe
    val shown = frame.shown
    val scan = frame.scan
    if (scan is Scan.Failed && missing) {
        Message("Original unavailable", "It is no longer on this phone, so this photo can't be developed.")
    } else if (scan is Scan.Failed) {
        val comfort = if (scan.originalMissing) "" else " The original is still here."
        Message("Couldn't develop this photo", scan.reason + comfort) {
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
            if (missing) "Opening the photo…" else "Developing ${recipe.label}…",
            patienceNote(missing, recipe.grain),
        ) {
            // Below the message rather than in it, as that is announced whenever it changes.
            val progress = (scan as? Scan.Developing)?.progress
            if (progress == null) {
                CircularProgressIndicator()
            } else {
                LinearProgressIndicator(
                    { progress.fraction },
                    Modifier.widthIn(max = 240.dp).fillMaxWidth(),
                    drawStopIndicator = {},
                )
                Text("${progress.percent}%", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/** Saves the photo on screen, or a copy of its original. */
@Composable
private fun FrameActions(model: DarkroomModel, frame: Frame, missing: Boolean) {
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
            // Still works once saved, as the copy may have been deleted in Gallery a moment ago.
        ) { Text(if (ready?.saved == true) "Saved" else "Save JPEG") }
    }
    val exportOriginal: @Composable (Modifier) -> Unit = { modifier ->
        OutlinedButton(
            { export.launchOr(negative.file.name, model::pickerMissing) },
            modifier,
            enabled = !missing && !model.busy,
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
