package com.camapp.probe

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.queue.Stage
import kotlin.math.roundToInt

private const val KEEPING_HINT =
    "Originals live only in clicada and are deleted if you uninstall it. Export the ones you want to keep."

/**
 * The contact sheet: every frame, newest first, and what its queue is up to. There is nothing here that changes the
 * camera.
 */
@Composable
internal fun Roll(model: DarkroomModel, scroll: LazyGridState, close: () -> Unit) {
    val frames by model.queueFrames.collectAsState()
    // The name of its original, as that is still the same photo if the frames get new numbers in the meantime.
    var doomed by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(OpenLocalDocument) { uri ->
        if (uri != null) model.importDng(uri)
    }
    val import = { picker.launchOr(arrayOf("*/*"), model::pickerMissing) }
    val landscape = isLandscape()
    Column(Modifier.fillMaxSize().safelight().safeDrawingPadding()) {
        DarkroomHeader(
            "Darkroom",
            photoCount(frames.orEmpty().size, roomy = landscape),
            back = "Camera",
            leave = close,
        ) {
            TextButton(import, enabled = !model.busy) { Text("Import DNG") }
        }
        RollNotices(model, frames.orEmpty())
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            if (frames?.isEmpty() == true) {
                Message(
                    "No photos yet",
                    "Take one with the camera, or import a DNG from this phone.",
                    Modifier.fillMaxSize(),
                ) { DarkroomKey("Import DNG", import, enabled = !model.busy) }
            } else {
                LazyVerticalGrid(
                    GridCells.Fixed(rollColumns(maxWidth, landscape, LocalDensity.current.fontScale)),
                    Modifier.fillMaxSize(),
                    scroll,
                    PaddingValues(horizontal = 12.dp, vertical = 8.dp),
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
                            // Lying down, there is no height for more than one row anyway.
                            Modifier.aspectRatio(if (landscape) 4f / 3 else 1f),
                        )
                    }
                    if (frames != null) item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            KEEPING_HINT,
                            Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
    frames?.find { it.original.name == doomed }?.let { frame ->
        DeleteDialog(frame, dismiss = { doomed = null }) {
            doomed = null
            model.deleteFrame(frame)
        }
    }
}

/** Two frames in a row, or four on a phone that lies on its side. Large text makes it fewer, a tablet more. */
internal fun rollColumns(width: Dp, landscape: Boolean, fontScale: Float): Int {
    val scale = fontScale.coerceAtLeast(1f)
    val usual = ((if (landscape) 4 else 2) / scale).roundToInt()
    return maxOf(1, usual, (width / (220.dp * scale)).toInt())
}

/** Whatever there is to say about the roll as a whole. Takes no room as long as that is nothing. */
@Composable
private fun RollNotices(model: DarkroomModel, frames: List<QueueFrame>) {
    val waiting by model.waitingToJoin.collectAsState()
    val captureProblems by model.captureProblems.collectAsState()
    val style = MaterialTheme.typography.bodyMedium
    val tallest = LocalConfiguration.current.screenHeightDp.dp * .3f
    Column(
        Modifier.fillMaxWidth().heightIn(max = tallest).verticalScroll(rememberScrollState()),
        Arrangement.spacedBy(4.dp),
    ) {
        QueueControls(model, frames)
        joiningNote(waiting.size)?.let { StatusText(it, failed = true, style) }
        captureProblems.forEach { StatusText(it.text, failed = true, style) }
        model.trouble?.let { StatusText(it.text, it.failed, style) }
        model.status?.let { StatusLine(it, hint = "") }
    }
}

@Composable
private fun QueueControls(model: DarkroomModel, frames: List<QueueFrame>) {
    val paused by model.queuePaused.collectAsState()
    val phone by model.resources.collectAsState()
    val problem by model.queueProblem.collectAsState()
    val notice = queueNotice(frames, paused, phone, problem)
    val keys = buildList<Pair<String, () -> Unit>> {
        if (problem != null) add("Retry" to model::retryQueue)
        // A pause outlasts the frames that it held up, so there has to be a way out of it.
        if (paused) add("Resume" to model::resumeQueue)
        else if (frames.unfinished) add("Pause all" to model::pauseQueue)
    }
    if (notice == null && keys.isEmpty()) return
    val words: @Composable (Modifier) -> Unit = { modifier ->
        Box(modifier) {
            notice?.let { StatusText(it, failed = problem != null, MaterialTheme.typography.bodyMedium) }
        }
    }
    val buttons: @Composable () -> Unit = {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), Arrangement.spacedBy(8.dp)) {
            for ((label, press) in keys) DarkroomKey(label, press)
        }
    }
    TextRoom { room ->
        if (room >= 300.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                words(Modifier.weight(1f))
                buttons()
            }
        } else {
            Column {
                words(Modifier)
                buttons()
            }
        }
    }
}

/** [shape] gives the picture its height. */
@Composable
private fun RollFrame(
    frame: QueueFrame,
    busy: Boolean,
    open: () -> Unit,
    retry: () -> Unit,
    delete: () -> Unit,
    shape: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val edited = remember(frame) { frame.edited }
    val summary = remember(frame) { frame.summary }
    val particulars = remember(frame) { frame.particulars }
    Column {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .clickable(enabled = frame.openable, onClickLabel = "Open", onClick = open)
                .padding(4.dp),
        ) {
            Thumbnail(frame.scan, Modifier.fillMaxWidth().then(shape).border(1.dp, printEdge))
            Row(
                Modifier.padding(top = 6.dp),
                Arrangement.spacedBy(8.dp),
                Alignment.CenterVertically,
            ) {
                Text(
                    frame.label,
                    color = TactilePalette.printAccent,
                    style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                )
                Text(
                    summary,
                    Modifier.weight(1f, fill = false),
                    overflow = TextOverflow.Ellipsis,
                    maxLines = 1,
                    style = MaterialTheme.typography.titleSmall,
                )
                if (edited) {
                    Box(
                        Modifier
                            .size(7.dp)
                            .background(TactilePalette.orange, CircleShape)
                            .semantics { contentDescription = "Edited" },
                    )
                }
            }
            Text(
                particulars,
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
                // Every frame has one, so it stays in the background.
                colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant),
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
