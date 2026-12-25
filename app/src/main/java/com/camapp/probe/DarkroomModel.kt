package com.camapp.probe

import android.app.Application
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.camapp.probe.Negatives.Negative
import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.Look
import com.camapp.probe.render.NeutralRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt

private const val OPEN_FRAME = "open"
private const val OPEN_RECIPE = "recipe"
private const val PREVIEW_EDGE = 2048f
internal const val JPEG_QUALITY = 95

// Shared by the whole process, because a copy or the current step of a render can outlive the screen
// that started it. The next one has to wait for it.
private val renders = Dispatchers.IO.limitedParallelism(1)
private val imports = Dispatchers.IO.limitedParallelism(1)

// In order, so that a photo reopened right after an edit is read only once that edit is written.
private val bookkeeping = Dispatchers.IO.limitedParallelism(1)

internal sealed interface Scan {
    data object Developing : Scan
    class Ready(
        val recipe: Recipe,
        val preview: ImageBitmap,
        val width: Int,
        val height: Int,
        val jpeg: ByteArray,
    ) : Scan
    class Failed(val reason: String) : Scan
}

/**
 * An open negative and how its [recipe] is coming out. [finished] is the last scan of it that was
 * ready, which may have used another recipe.
 */
internal class Frame(val negative: Negative, val recipe: Recipe, val scan: Scan, val finished: Scan.Ready?) {
    /** The photo to look at, if any. After a failure there is none, as the failure takes its place. */
    val shown: Scan.Ready? get() = finished.takeIf { scan !is Scan.Failed }
}

/** What a screen's status line reports: the task it is running, or how its last one went. */
internal sealed interface Status {
    val text: String
}

internal enum class Task(override val text: String) : Status {
    Import("Copying and checking the file…"),
    SaveJpeg("Saving JPEG…"),
    ExportOriginal("Copying the original…"),
}

internal class Notice(override val text: String, val failed: Boolean = false) : Status

/**
 * The darkroom's state. It survives rotation, and reopens the same frame with the same recipe after
 * process death. Other than that, a photo opens as it last came out, but without its grain.
 * [openExport] opens the file that an original is copied to, and must empty it.
 */
internal class DarkroomModel(
    app: Application,
    private val saved: SavedStateHandle,
    private val openExport: (Uri) -> OutputStream?,
) : AndroidViewModel(app) {
    /** The one that Android calls. It looks for exactly these parameters, so a default won't do. */
    constructor(app: Application, saved: SavedStateHandle) : this(
        app,
        saved,
        // Truncate, or replacing a longer file would leave its tail behind the DNG.
        openExport = { app.contentResolver.openOutputStream(it, "wt") },
    )

    val negatives = Negatives(app.noBackupFilesDir)
    private val recipes = Recipes(File(app.noBackupFilesDir, "recipes"))
    private val resolver = app.contentResolver
    private var opening: Job? = null
    private var development: Job? = null
    private val listing = Mutex()

    /** Null until the first listing. */
    var roll by mutableStateOf<List<Negative>?>(null)
        private set
    var frame by mutableStateOf<Frame?>(null)
        private set

    /** The film to go back to while the open frame shows Neutral for comparison. */
    private var film by mutableStateOf<Frame?>(null)

    /** The recipe of the film that the open frame is compared with, or null outside a comparison. */
    val compared: Recipe? get() = film?.recipe
    val comparing: Boolean get() = film != null

    /** The neutral scan of the open negative, once there is one. With it, comparing again is instant. */
    private var neutral: Scan.Ready? = null

    /** The last recipe of the open negative that was sent to the disk, which never has grain. */
    private var remembered: Recipe? = null

    /**
     * Says that the open photo won't reopen with its look, as long as that is so. It stands beside
     * [status], where a running task or its result would hide it.
     */
    var unremembered by mutableStateOf<Notice?>(null)
        private set

    /**
     * Keyed by the frame each status belongs to, or null for the roll. A task that finishes after its
     * screen was left reports there, not on whatever screen is open by then.
     */
    private var statuses by mutableStateOf(emptyMap<Negative?, Status>())

    /** The status of the screen that is open now. */
    val status: Status? get() = statuses[frame?.negative]

    /** Whether the open screen is copying or saving. Development carries on independently. */
    val busy: Boolean get() = status is Task

    init {
        saved.get<String>(OPEN_FRAME)?.let { name ->
            load(saved.get<String>(OPEN_RECIPE)?.let { Recipe.parse(it) }) { negatives.find(name) }
        }
    }

    /** Lists one at a time, so an older listing can't replace one that already has a new photo. */
    suspend fun refresh() = listing.withLock {
        roll = withContext(Dispatchers.IO) { negatives.list() }
    }

    /** Opens a frame with the last recipe that worked for it. The [frame] changes once that is read. */
    fun develop(negative: Negative) {
        if (frame?.negative == negative) cancelOpening() else load { negative }
    }

    /** Opens what [find] returns, with [recipe] or else its last one. Reads the disk off this thread. */
    private fun load(recipe: Recipe? = null, find: () -> Negative?) {
        cancelOpening()
        opening = viewModelScope.launch {
            val (negative, chosen) = withContext(bookkeeping) {
                find()?.let { it to (recipe ?: recipes.find(it) ?: Recipe()) }
            } ?: return@launch
            start(negative, chosen)
        }
    }

    private fun cancelOpening() {
        opening?.cancel()
        opening = null
    }

    /**
     * Opens a frame, or changes the recipe of the open one, and renders it. Whatever was still
     * rendering is dropped. Asking again for what is already there or on its way changes nothing.
     * Another recipe ends a comparison, but trying its failed render again doesn't.
     */
    fun develop(negative: Negative, recipe: Recipe) {
        cancelOpening()
        start(negative, recipe)
    }

    /** The work of [develop]. The [opening] job ends with it, so this must not cancel that. */
    private fun start(negative: Negative, recipe: Recipe) {
        val open = frame?.takeIf { it.negative == negative }
        if (open == null) forgetFrame()
        // During a comparison, the last scan of the film rather than the Neutral on screen.
        val finished = film?.finished ?: open?.finished
        if (open == null || open.recipe != recipe) {
            film = null
        } else if (open.scan !is Scan.Failed) {
            return
        }
        if (!comparing) keepOpen(negative, recipe)
        show(negative, recipe, finished)
    }

    /** Has the darkroom reopen [negative] with [recipe] after process death. */
    private fun keepOpen(negative: Negative, recipe: Recipe) {
        saved[OPEN_FRAME] = negative.file.name
        saved[OPEN_RECIPE] = recipe.format()
    }

    /** Changes the look of the open frame. Grain and adjustments stay between films, but not through Neutral. */
    fun choose(look: Look) = revise { Recipe.of(look, it.grain, it.adjustments) }

    /** Turns grain on or off in the open frame. Does nothing to a neutral render. */
    fun setGrain(on: Boolean) = revise { Recipe.of(it.look, on, it.adjustments) }

    /** Changes the adjustments of the open frame. Does nothing to a neutral render. */
    fun adjust(adjustments: Adjustments) = revise { Recipe.of(it.look, it.grain, adjustments) }

    fun resetAdjustments() = adjust(Adjustments())

    /**
     * Starts from the current recipe, as the screen may not have caught up with the last change.
     * During a comparison that is the film's, not the Neutral it is compared with. Either way the
     * comparison ends, without rendering the film again if it is about to change.
     */
    private fun revise(change: (Recipe) -> Recipe) {
        val open = frame ?: return
        val base = film ?: open
        val next = change(base.recipe)
        when {
            comparing && next == open.recipe -> keepNeutral(open)
            comparing && next == base.recipe -> {
                cancelOpening()
                compare()
            }
            else -> develop(base.negative, next)
        }
    }

    /**
     * Ends a comparison on the Neutral in [open]. Its render carries on, unless it failed and has to
     * start over.
     */
    private fun keepNeutral(open: Frame) {
        cancelOpening()
        dismissNotice()
        film = null
        keepOpen(open.negative, open.recipe)
        when (open.scan) {
            is Scan.Ready -> remember(open.negative, open.recipe)
            is Scan.Failed -> show(open.negative, open.recipe, open.finished)
            Scan.Developing -> Unit // Remembered once it is ready.
        }
    }

    /**
     * Shows the open film as Neutral, or goes back from there to the film. A finished film is back at
     * once. An unfinished one starts over, as only one render runs at a time. A comparison is never
     * remembered: reopening the photo or the app brings back the film.
     */
    fun compare() {
        val back = film
        if (back != null) {
            film = null
            show(back.negative, back.recipe, back.finished)
        } else {
            val open = frame?.takeIf { it.recipe.film } ?: return
            film = open
            show(open.negative, Recipe(Look.Neutral), open.finished)
        }
    }

    /** Puts [recipe] on screen, from a scan that is still around or else from a new render. */
    private fun show(negative: Negative, recipe: Recipe, finished: Scan.Ready?) {
        development?.cancel()
        dismissNotice()
        val ready = listOfNotNull(finished, neutral).find { it.recipe == recipe }
        if (ready != null) {
            finish(negative, ready)
            return
        }
        frame = Frame(negative, recipe, Scan.Developing, finished)
        development = viewModelScope.launch {
            val scan = try {
                withContext(renders) { renderScan(negative.file, recipe) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Scan.Failed(refusal(e))
            } catch (_: OutOfMemoryError) {
                Scan.Failed("There isn't enough free memory. Close other apps and try again.")
            }
            // A render that fails after being cancelled throws its own error, not a cancellation.
            ensureActive()
            if (scan is Scan.Ready) {
                finish(negative, scan)
            } else {
                frame = Frame(negative, recipe, scan, finished)
            }
        }
    }

    /** Shows [scan]. Unless it is only for comparison, the photo opens with its recipe from now on. */
    private fun finish(negative: Negative, scan: Scan.Ready) {
        frame = Frame(negative, scan.recipe, scan, scan)
        if (!scan.recipe.film) neutral = scan
        if (!comparing) remember(negative, scan.recipe)
    }

    /**
     * Saves [recipe] unless that was already done. Closing the photo or the darkroom right away doesn't
     * stop this.
     */
    private fun remember(negative: Negative, recipe: Recipe) {
        val persisted = recipe.copy(grain = false)
        if (persisted == remembered && unremembered == null) return
        remembered = persisted
        viewModelScope.launch {
            val failure = try {
                withContext(NonCancellable + bookkeeping) { recipes.save(negative, persisted) }
                null
            } catch (_: IOException) {
                Notice("CamApp couldn't remember the look of this photo. Check free storage.", failed = true)
            }
            // By now another photo may be open, or a newer recipe on its way to the disk.
            if (frame?.negative == negative && remembered == persisted) unremembered = failure
        }
    }

    /** Closes the open photo, or stops one that is about to open. */
    fun closeFrame() {
        cancelOpening()
        development?.cancel()
        dismissNotice()
        for (key in listOf(OPEN_FRAME, OPEN_RECIPE)) saved.remove<Any>(key)
        frame = null
        forgetFrame()
    }

    /** Drops what is only true of the negative that was open until now. */
    private fun forgetFrame() {
        film = null
        neutral = null
        remembered = null
        unremembered = null
    }

    /** A running task stays, so its result is there on return. */
    private fun dismissNotice() {
        if (status is Notice) statuses -= frame?.negative
    }

    fun importDng(source: Uri) = perform(
        origin = null,
        Task.Import,
        failure = { "Not imported. ${refusal(it)}" },
    ) {
        withContext(imports) {
            checkNotNull(resolver.openInputStream(source)).use { negatives.admit(it) }
        }
        refresh()
        "Imported. Open it to see the photo."
    }

    /** Saves the very JPEG that [scan] previews, whatever the frame has moved on to since. */
    fun saveJpeg(negative: Negative, scan: Scan.Ready) = perform(
        origin = negative,
        Task.SaveJpeg,
        failure = { "The ${scan.recipe.label} JPEG of ${negative.label} wasn't saved. Check free storage and try again." },
    ) {
        withContext(Dispatchers.IO) {
            resolver.publishJpeg(jpegName(negative, scan.recipe), scan.jpeg)
        }
        "${scan.recipe.label} JPEG of ${negative.label} saved to the $GALLERY_FOLDER album in Gallery."
    }

    fun exportOriginal(negative: Negative, target: Uri) = perform(
        origin = negative,
        Task.ExportOriginal,
        failure = { "The copy of ${negative.label} failed and may be incomplete. The original is still here." },
    ) {
        withContext(Dispatchers.IO) {
            checkNotNull(openExport(target)).use { output ->
                negative.file.inputStream().use { it.copyTo(output) }
            }
        }
        "Original of ${negative.label} exported."
    }

    fun pickerMissing() {
        statuses += frame?.negative to Notice("This phone has no app for choosing files.", failed = true)
    }

    /** Runs [work] unless [origin] is already busy, then reports the message it returns there. */
    private fun perform(
        origin: Negative?,
        task: Task,
        failure: (Exception) -> String,
        work: suspend () -> String,
    ) {
        if (statuses[origin] is Task) return
        statuses += origin to task
        viewModelScope.launch {
            val notice = try {
                Notice(work())
            } catch (e: CancellationException) {
                statuses -= origin
                throw e
            } catch (e: Exception) {
                Notice(failure(e), failed = true)
            }
            statuses += origin to notice
        }
    }
}

/** What Gallery calls the JPEG of [negative] made with [recipe]. */
internal fun jpegName(negative: Negative, recipe: Recipe): String {
    val grain = if (recipe.grain) "_Grain" else ""
    val adjusted = if (recipe.adjusted) "_Adjusted" else ""
    return "${negative.file.nameWithoutExtension}_${recipe.look.name}$grain$adjusted.jpg"
}

/** The DNG reader words its IllegalArgumentExceptions for people. Other messages are for developers. */
private fun refusal(error: Exception) =
    (error as? IllegalArgumentException)?.message ?: "The file couldn't be read."

/**
 * Renders to the JPEG that Gallery would get and previews that same JPEG. The full-size bitmap
 * never leaves this function, so nothing on screen can leak it or draw it after it is recycled.
 * Cancelling the scope stops it at the next band or step.
 */
private fun CoroutineScope.renderScan(file: File, recipe: Recipe): Scan.Ready {
    val bitmap = NeutralRenderer.render(file, recipe.look, recipe.grain, recipe.adjustments) { ensureActive() }
    val width = bitmap.width
    val height = bitmap.height
    val compressed = ByteArrayOutputStream()
    try {
        ensureActive()
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, compressed)) { "JPEG encoding failed." }
    } finally {
        bitmap.recycle() // Before the JPEG is copied out, so memory never holds all three.
    }
    ensureActive()
    val jpeg = compressed.toByteArray()
    val shrink = minOf(1f, PREVIEW_EDGE / maxOf(width, height))
    val preview = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(jpeg))) { decoder, _, _ ->
        decoder.setTargetSize(
            (width * shrink).roundToInt().coerceAtLeast(1),
            (height * shrink).roundToInt().coerceAtLeast(1),
        )
    }
    return Scan.Ready(recipe, preview.asImageBitmap(), width, height, jpeg)
}
