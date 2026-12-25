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
import com.camapp.probe.render.Look
import com.camapp.probe.render.NeutralRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt

private const val OPEN_FRAME = "open"
private const val OPEN_LOOK = "look"
internal const val OPEN_GRAIN = "grain"
private const val PREVIEW_EDGE = 2048f
internal const val JPEG_QUALITY = 95

// Shared by the whole process, because a copy or the current step of a render can outlive the screen
// that started it. The next one has to wait for it.
private val renders = Dispatchers.IO.limitedParallelism(1)
private val imports = Dispatchers.IO.limitedParallelism(1)

/** What to make of a negative. Only film can have [grain], so use [of] where the look may not be one. */
internal data class Recipe(val look: Look = Look.Tungsten, val grain: Boolean = false) {
    val film get() = look.film
    val label get() = if (grain) "${look.label} with grain" else look.label

    /** What to fall back on if this one fails. It asks less of the photo and of the phone. */
    val simpler: Recipe?
        get() = when {
            grain -> copy(grain = false)
            film -> Recipe(Look.Neutral)
            else -> null
        }

    init {
        require(film || !grain) { "A neutral render has no grain." }
    }

    companion object {
        /** [look], with [grain] if it can have any. */
        fun of(look: Look, grain: Boolean) = Recipe(look, grain && look.film)
    }
}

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
internal class Frame(val negative: Negative, val recipe: Recipe, val scan: Scan, val finished: Scan.Ready?)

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
 * The darkroom's state. It survives rotation, and reopens the same frame after process death.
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
    private val resolver = app.contentResolver
    private var development: Job? = null
    private val listing = Mutex()

    /** Null until the first listing. */
    var roll by mutableStateOf<List<Negative>?>(null)
        private set
    var frame by mutableStateOf<Frame?>(null)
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
        saved.get<String>(OPEN_FRAME)?.let { negatives.find(it) }?.let { develop(it, savedRecipe()) }
    }

    /** Lists one at a time, so an older listing can't replace one that already has a new photo. */
    suspend fun refresh() = listing.withLock {
        roll = withContext(Dispatchers.IO) { negatives.list() }
    }

    /**
     * Opens a frame, or changes the recipe of the open one, and renders it. Whatever was still
     * rendering is dropped. Asking again for what is already there or on its way changes nothing.
     */
    fun develop(negative: Negative, recipe: Recipe = Recipe()) {
        val open = frame?.takeIf { it.negative == negative }
        if (open != null && open.recipe == recipe && open.scan !is Scan.Failed) return
        development?.cancel()
        dismissNotice()
        saved[OPEN_FRAME] = negative.file.name
        saved[OPEN_LOOK] = recipe.look.name
        saved[OPEN_GRAIN] = recipe.grain
        val finished = open?.finished
        if (finished != null && finished.recipe == recipe) {
            frame = Frame(negative, recipe, finished, finished)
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
            frame = Frame(negative, recipe, scan, scan as? Scan.Ready ?: finished)
        }
    }

    /** Changes the look of the open frame. Grain stays on between films, but not through Neutral. */
    fun choose(look: Look) = revise { Recipe.of(look, it.grain) }

    /** Turns grain on or off in the open frame. Does nothing to a neutral render. */
    fun setGrain(on: Boolean) = revise { Recipe.of(it.look, on) }

    /** Starts from the current recipe, as the screen may not have caught up with the last change. */
    private fun revise(change: (Recipe) -> Recipe) {
        frame?.let { develop(it.negative, change(it.recipe)) }
    }

    private fun savedRecipe(): Recipe {
        val look = Look.entries.find { it.name == saved.get<String>(OPEN_LOOK) } ?: return Recipe()
        return Recipe.of(look, saved.get<Boolean>(OPEN_GRAIN) == true)
    }

    fun closeFrame() {
        development?.cancel()
        dismissNotice()
        for (key in listOf(OPEN_FRAME, OPEN_LOOK, OPEN_GRAIN)) saved.remove<Any>(key)
        frame = null
    }

    /** Call when leaving the open screen. A running task stays, so its result is there on return. */
    fun dismissNotice() {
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
    return "${negative.file.nameWithoutExtension}_${recipe.look.name}$grain.jpg"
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
    val bitmap = NeutralRenderer.render(file, recipe.look, recipe.grain) { ensureActive() }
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
