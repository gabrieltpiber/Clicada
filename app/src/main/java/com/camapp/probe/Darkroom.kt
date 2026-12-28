package com.camapp.probe

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.render.Aspect
import com.camapp.probe.render.CameraKit
import com.camapp.probe.render.Look
import com.camapp.probe.render.sensorAspectOf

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

/** The print of one photo. Everything here changes only that, and never what the camera is set to. */
@Composable
private fun OpenFrame(model: DarkroomModel, frame: Frame) {
    val negative = frame.negative
    val zoom = rememberZoom(negative.file)
    val frames by model.queueFrames.collectAsState()
    val entry = frames?.find { it.original == negative.file }
    // Then the scan that the queue has made is all that is left.
    val missing = entry?.originalMissing == true
    var adjusting by rememberSaveable { mutableStateOf(false) }
    var parameter by rememberSaveable { mutableStateOf(Parameter.Exposure) }
    var sheet by rememberSaveable(negative.file.name) { mutableStateOf<KitSheet?>(null) }
    // The shape of the photo itself, for the drawings of what it is cut to. Each scan on screen tells what it can, and
    // the rest stays as it was. A photo that opens as a square counts as wide until it shows as anything else: the queue
    // has no other scan of it, and only the DNG would tell, which is not to be read here.
    var wide by rememberSaveable(negative.file.name) { mutableStateOf(true) }
    var sensorAspect by rememberSaveable(negative.file.name) { mutableFloatStateOf(CameraKit.SENSOR_ASPECT) }
    frame.shown?.let { scan ->
        SideEffect {
            scan.wideNegative?.let { wide = it }
            scan.sensorAspect?.let { sensorAspect = it }
        }
    }
    var fullscreen by rememberSaveable(negative.file.name) { mutableStateOf(false) }
    val inspection = model.inspector.view
    val choosing = sheet.takeUnless { missing }
    // Forgotten rather than hidden, so that it doesn't come back by itself once there is a photo again.
    if (fullscreen && (frame.shown == null || inspection != null || choosing != null)) SideEffect { fullscreen = false }
    if (inspection != null) {
        Microscope(model, inspection, listOfNotNull(entry?.label, negative.label).joinToString("   ·   "))
        return
    }
    val shown = frame.shown
    if (fullscreen && shown != null && choosing == null) {
        FullscreenPhoto(frame, shown, model.showingOriginal, zoom) { fullscreen = false }
        return
    }
    // While the photo shows something else for comparison, the controls stay with the print that they change.
    val recipe = model.compared ?: frame.recipe
    val landscape = isLandscape()
    val close = { sheet = null }
    // Neutral has nothing to adjust, but the next film has its adjustments open again.
    val expanded = adjusting && recipe.film
    // With large text there is no room for these keys to stay put, and beside the work there never is.
    val savesPinned = !landscape && !isLargeText()
    // These go before the darkroom's own handler, which closes the photo, and the last one goes first.
    BackHandler(enabled = expanded && !landscape && !missing) { adjusting = false }
    BackHandler(enabled = choosing != null, onBack = close)
    Column(Modifier.fillMaxSize().safelight().safeDrawingPadding()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (choosing != null) {
                val photo = entry?.let { "Photo ${it.label}" } ?: "This photo"
                val subtitle = if (landscape) "$photo. The camera stays as it is." else photo
                PrintSheet(model, choosing, recipe, subtitle, wide, sensorAspect, close)
            } else {
                Bench(
                    header = {
                        DarkroomHeader(
                            entry?.label ?: "Photo",
                            printStatus(recipe, model.originalRecipe),
                            back = "All photos",
                            leave = model::closeFrame,
                        ) {
                            IconButton({ fullscreen = true }, enabled = shown != null) { Icon(expand, "Fullscreen") }
                            val roll = frames.orEmpty()
                            Turn("Newer photo", 90f, roll.neighbour(negative.file, newer = true), model::open)
                            Turn("Older photo", 270f, roll.neighbour(negative.file, newer = false), model::open)
                        }
                    },
                    content = { PrintStage(model, frame, missing, zoom, it) { fullscreen = true } },
                    caption = {
                        PhotoCaption(
                            frame,
                            model.compared,
                            model.showingOriginal,
                            if (missing) null else model::compare,
                            zoom,
                        )
                    },
                    actions = {
                        if (savesPinned) FrameActions(model, frame, missing)
                        if (!missing) {
                            PrintActions(model, recipe, expanded.takeUnless { landscape }) { adjusting = !adjusting }
                        } else if (savesPinned) {
                            Spacer(Modifier.height(8.dp))
                        }
                    },
                    // On an S23, all adjustments of a film with grain fit into this.
                    share = if (expanded && savesPinned) .68f else .6f,
                    fadeBeside = true,
                ) {
                    model.unremembered?.let { StatusText(it.text, it.failed, MaterialTheme.typography.bodySmall) }
                    val status = @Composable {
                        StatusLine(
                            model.status,
                            hint = if (missing) missingNote(savable = frame.scan is Scan.Ready)
                            else "The ${negative.size.megabytes} DNG keeps its metadata and any location.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    // The adjustments need the room more than a hint does, but not more than news.
                    val hintLast = expanded && !landscape && !missing && model.status == null
                    if (!hintLast) status()
                    if (!missing) {
                        DevelopControls(model, recipe, open = expanded || landscape, parameter) { parameter = it }
                    }
                    // Stays enabled where a closer look isn't possible, as choosing one explains why.
                    ModeBar(InspectionMode.Frame, enabled = frame.shown != null) {
                        model.inspect(it, zoom.focus.x, zoom.focus.y)
                    }
                    if (hintLast) status()
                    if (!savesPinned) FrameActions(model, frame, missing)
                }
            }
        }
        EquipmentRail(
            recipe.usedKit.body,
            recipe.usedKit.aspect,
            recipe.usedKit.optic,
            recipe.look,
            choosing,
            printMode = true,
            landscape = wide,
            sensorAspect = sensorAspect,
            enabled = !missing,
            onSelectSheet = { sheet = if (sheet == it) null else it },
        )
    }
    model.replacement?.takeUnless { missing }?.let {
        val recoverable = model.originalRecipe?.look == recipe.look
        ReplaceDialog(recipe.look, it.look, recoverable, model::cancelReplacement, model::confirmReplacement)
    }
}

/** A photo without a kit counts as taken with the usual one, see [DarkroomModel.chooseBody]. */
private val Recipe.usedKit get() = kit ?: CameraKit()

/**
 * Whether the photo that this was made of is at least as wide as high. Null if that can't be told, as a square is the
 * one shape that doesn't turn with the photo.
 */
private val Scan.Ready.wideNegative: Boolean?
    get() = if (recipe.usedKit.aspect != Aspect.Square) width >= height else null

/** The shape of the photo that this was made of, as in [Aspect.ratio]. Null if this was cut to another one. */
private val Scan.Ready.sensorAspect: Float?
    get() = if (recipe.usedKit.aspect == Aspect.Full) sensorAspectOf(width, height) else null

/** Leads to the photo [next] to the open one. The chevron points down, so it takes a turn by [degrees]. */
@Composable
private fun RowScope.Turn(label: String, degrees: Float, next: QueueFrame?, open: (QueueFrame) -> Unit) {
    IconButton({ next?.let(open) }, enabled = next != null) { Icon(chevron, label, Modifier.rotate(degrees)) }
}

/**
 * What there is to choose from for the open photo, in place of all but the rail. A choice closes it, but for that of an
 * aspect. The photo behind it changes at once either way.
 */
@Composable
private fun PrintSheet(
    model: DarkroomModel,
    sheet: KitSheet,
    recipe: Recipe,
    subtitle: String,
    wide: Boolean,
    sensorAspect: Float,
    close: () -> Unit,
) {
    val area = Modifier.fillMaxSize()
    when (sheet) {
        KitSheet.Body -> BodyChooserSheet(recipe.usedKit.body, recipe.usedKit.aspect, subtitle, wide, sensorAspect,
            onChooseBody = {
                close()
                model.chooseBody(it)
            },
            onChooseAspect = { model.chooseAspect(it) },
            onClose = close, area)
        KitSheet.Lens -> LensChooserSheet(recipe.usedKit.optic, subtitle, wide, {
            close()
            model.chooseOptic(it)
        }, close, area)
        KitSheet.Film -> FilmChooserSheet(recipe.look, subtitle, requireReferenceConfirm = false, wide, {
            close()
            model.choose(it)
        }, close, area)
    }
}

@Composable
private fun ReplaceDialog(
    old: Look,
    new: Look,
    recoverable: Boolean,
    dismiss: () -> Unit,
    replace: () -> Unit,
) = AlertDialog(
    onDismissRequest = dismiss,
    title = { Text("Switch to ${new.label}?") },
    text = { Text(replacementNote(old.label, recoverable)) },
    confirmButton = { TextButton(replace) { Text("Switch") } },
    dismissButton = { TextButton(dismiss) { Text("Cancel") } },
)

/** The photo on a dark mat. A tag says so while that isn't the print but the original. */
@Composable
private fun PrintStage(
    model: DarkroomModel,
    frame: Frame,
    missing: Boolean,
    zoom: Zoom,
    modifier: Modifier,
    enlarge: () -> Unit,
) {
    Box(
        modifier
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(MaterialTheme.shapes.extraSmall)
            .background(Color.Black.copy(alpha = .4f))
            .padding(8.dp),
        Alignment.Center,
    ) {
        ScanView(frame, missing, model.comparing, zoom, enlarge) { model.develop(frame.negative, it) }
        if (model.showingOriginal && frame.shown != null) {
            // The caption says the same.
            OriginalTag(frame, Modifier.align(Alignment.BottomCenter).clearAndSetSemantics {})
        }
    }
}

/** Says over the photo that this is the original, or that it is on its way. */
@Composable
internal fun OriginalTag(frame: Frame, modifier: Modifier) = Text(
    if (frame.scan is Scan.Developing) "Developing the original…" else "As shot",
    modifier
        .padding(bottom = 12.dp)
        .background(Color.Black.copy(alpha = .85f), MaterialTheme.shapes.small)
        .padding(horizontal = 14.dp, vertical = 6.dp),
    color = TactilePalette.paper,
    style = MaterialTheme.typography.labelLarge,
)

/** The photo to look at can come from an earlier recipe, and then [PhotoCaption] says so. */
@Composable
private fun ScanView(
    frame: Frame,
    missing: Boolean,
    comparing: Boolean,
    zoom: Zoom,
    enlarge: () -> Unit,
    develop: (Recipe) -> Unit,
) {
    val recipe = frame.recipe
    val shown = frame.shown
    val scan = frame.scan
    if (scan is Scan.Failed && missing) {
        Message("Original unavailable", "It is no longer on this phone, so this photo can't be developed.")
    } else if (scan is Scan.Failed) {
        val comfort = if (scan.originalMissing) "" else " The original is still here."
        Message("Couldn't develop this photo", scan.reason + comfort) {
            // Something simpler than the original would take the place of the print.
            recipe.simpler?.takeUnless { comparing }?.let { simpler ->
                Button({ develop(simpler) }) {
                    Text(if (recipe.grain) "Develop without grain" else "Develop ${simpler.label}")
                }
            }
            OutlinedButton({ develop(recipe) }) { Text("Try again") }
        }
    } else if (shown != null) {
        ZoomablePhoto(shown.preview, frame.describe(shown), zoom, Modifier.fillMaxSize(), "View fullscreen", enlarge)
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

/** What a screen reader says for the [shown] photo. Says that it is the original if [showingOriginal]. */
internal fun Frame.describe(shown: Scan.Ready, showingOriginal: Boolean = false): String {
    val state = when {
        !showingOriginal -> ""
        scan is Scan.Developing -> ", developing the original"
        else -> ", as shot"
    }
    return "${shown.recipe.label} render of ${negative.label}$state"
}

/** Saves the photo on screen, or a copy of its original. */
@Composable
private fun FrameActions(model: DarkroomModel, frame: Frame, missing: Boolean) {
    val negative = frame.negative
    // Not an older photo that is still on screen, nor one that the print is only compared with.
    val ready = (frame.scan as? Scan.Ready).takeUnless { model.comparing }
    val export = rememberLauncherForActivityResult(CreateDocument("image/x-adobe-dng")) { uri ->
        if (uri != null) model.exportOriginal(negative, uri)
    }
    val save: @Composable (Modifier) -> Unit = { modifier ->
        DarkroomKey(
            // Still works once saved, as the copy may have been deleted in Gallery a moment ago.
            if (ready?.saved == true) "Saved" else "Save JPEG",
            { if (ready != null) model.saveJpeg(negative, ready) },
            modifier,
            enabled = ready != null && !model.busy,
        )
    }
    val exportOriginal: @Composable (Modifier) -> Unit = { modifier ->
        DarkroomKey(
            "Export DNG",
            { export.launchOr(negative.file.name, model::pickerMissing) },
            modifier,
            enabled = !missing && !model.busy,
        )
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
