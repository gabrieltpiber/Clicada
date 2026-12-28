package com.camapp.probe

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.queue.Stage

/** Every frame, newest first, and what its queue is up to. */
@Composable
internal fun Roll(model: DarkroomModel, scroll: LazyGridState, close: () -> Unit) {
    val frames by model.queueFrames.collectAsState()
    val waiting by model.waitingToJoin.collectAsState()
    val captureProblems by model.captureProblems.collectAsState()
    // The name of its original, as that is still the same photo if the frames get new numbers in the meantime.
    var doomed by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(OpenLocalDocument) { uri ->
        if (uri != null) model.importDng(uri)
    }
    Workbench("Darkroom", close,
        content = { modifier ->
            if (frames?.isEmpty() == true) {
                Message("No photos yet", "Take one with the camera, or import a DNG from this phone.", modifier)
            } else {
                // Larger text gets wider cells, down to a single column.
                val cell = 156.dp * LocalDensity.current.fontScale.coerceIn(1f, 2f)
                LazyVerticalGrid(
                    GridCells.Adaptive(cell),
                    modifier,
                    scroll,
                    PaddingValues(horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // Without keys, a new photo shows up at the top instead of above the scrolled view.
                    items(frames.orEmpty()) { frame ->
                        RollFrame(
                            frame,
                            busy = model.busy,
                            open = { model.open(frame) },
                            retry = { model.retryFrame(frame) },
                            delete = { doomed = frame.original.name },
                        )
                    }
                }
            }
        },
        controls = {
            QueueControls(model, frames.orEmpty())
            joiningNote(waiting.size)?.let { StatusText(it, failed = true, MaterialTheme.typography.bodyMedium) }
            captureProblems.forEach { StatusText(it.text, failed = true, MaterialTheme.typography.bodyMedium) }
            model.trouble?.let { StatusText(it.text, it.failed, MaterialTheme.typography.bodyMedium) }
            StatusLine(
                model.status,
                hint = "Originals live only in clicada and are deleted if you uninstall it. Export the ones you want to keep.",
            )
            Button(
                { picker.launchOr(arrayOf("*/*"), model::pickerMissing) },
                Modifier.padding(horizontal = gutter).fillMaxWidth(),
                enabled = !model.busy,
            ) { Text("Import DNG") }
        })
    frames?.find { it.original.name == doomed }?.let { frame ->
        DeleteDialog(frame, dismiss = { doomed = null }) {
            doomed = null
            model.deleteFrame(frame)
        }
    }
}

@Composable
private fun QueueControls(model: DarkroomModel, frames: List<QueueFrame>) {
    val paused by model.queuePaused.collectAsState()
    val phone by model.resources.collectAsState()
    val problem by model.queueProblem.collectAsState()
    queueNotice(frames, paused, phone, problem)?.let {
        StatusText(it, failed = problem != null, MaterialTheme.typography.bodyMedium)
    }
    val wide = Modifier.padding(horizontal = gutter).fillMaxWidth()
    if (problem != null) OutlinedButton(model::retryQueue, wide) { Text("Retry") }
    // A pause outlasts the frames that it held up, so there has to be a way out of it.
    if (paused) {
        OutlinedButton(model::resumeQueue, wide) { Text("Resume") }
    } else if (frames.unfinished) {
        OutlinedButton(model::pauseQueue, wide) { Text("Pause all") }
    }
}

@Composable
private fun RollFrame(
    frame: QueueFrame,
    busy: Boolean,
    open: () -> Unit,
    retry: () -> Unit,
    delete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .clickable(enabled = frame.openable, onClickLabel = "Open", onClick = open)
                .padding(4.dp),
            Arrangement.spacedBy(4.dp),
        ) {
            Thumbnail(frame.scan, Modifier.fillMaxWidth().aspectRatio(4f / 3).clip(MaterialTheme.shapes.extraSmall))
            Text("${frame.label} · ${frame.state}", style = MaterialTheme.typography.titleSmall)
            Text(
                frame.detail,
                color = if (frame.troubled) colors.error else colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Row {
            if (frame.stage == Stage.Failed && !frame.originalMissing) {
                TextButton(retry, Modifier.semantics { contentDescription = "Retry photo ${frame.label}" }) {
                    Text("Retry")
                }
            }
            TextButton(
                delete,
                Modifier.semantics { contentDescription = "Delete photo ${frame.label}" },
                enabled = !busy,
            ) { Text("Delete") }
        }
    }
}

@Composable
private fun DeleteDialog(frame: QueueFrame, dismiss: () -> Unit, delete: () -> Unit) = AlertDialog(
    onDismissRequest = dismiss,
    title = { Text("Delete photo ${frame.label}?") },
    text = {
        Text("This removes the original and its scan from clicada for good. Copies you saved outside clicada will stay.")
    },
    confirmButton = { TextButton(delete) { Text("Delete") } },
    dismissButton = { TextButton(dismiss) { Text("Cancel") } },
)

/** Offers only files on this phone. Providers label DNGs inconsistently, so any type can be picked. */
private object OpenLocalDocument : OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}
