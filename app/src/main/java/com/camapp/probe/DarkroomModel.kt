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
import java.nio.ByteBuffer
import kotlin.math.roundToInt

private const val OPEN_FRAME = "open"
private const val PREVIEW_EDGE = 2048f
private const val JPEG_QUALITY = 95

// Shared by the whole process, because a copy or the current step of a render can outlive the screen
// that started it. The next one has to wait for it.
private val renders = Dispatchers.IO.limitedParallelism(1)
private val imports = Dispatchers.IO.limitedParallelism(1)

internal sealed interface Scan {
    data object Developing : Scan
    class Ready(val preview: ImageBitmap, val width: Int, val height: Int, val jpeg: ByteArray) : Scan
    class Failed(val reason: String) : Scan
}

internal class Frame(val negative: Negative, val scan: Scan)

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

/** The darkroom's state. It survives rotation, and reopens the same frame after process death. */
internal class DarkroomModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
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
        saved.get<String>(OPEN_FRAME)?.let { negatives.find(it) }?.let { develop(it) }
    }

    /** Lists one at a time, so an older listing can't replace one that already has a new photo. */
    suspend fun refresh() = listing.withLock {
        roll = withContext(Dispatchers.IO) { negatives.list() }
    }

    /** Opens a frame and renders it, dropping whatever was open before. */
    fun develop(negative: Negative) {
        development?.cancel()
        dismissNotice()
        saved[OPEN_FRAME] = negative.file.name
        frame = Frame(negative, Scan.Developing)
        development = viewModelScope.launch {
            val scan = try {
                withContext(renders) { renderScan(negative.file) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Scan.Failed(refusal(e))
            } catch (_: OutOfMemoryError) {
                Scan.Failed("There isn't enough free memory. Close other apps and try again.")
            }
            // A render that fails after being cancelled throws its own error, not a cancellation.
            ensureActive()
            frame = Frame(negative, scan)
        }
    }

    fun closeFrame() {
        development?.cancel()
        dismissNotice()
        saved.remove<String>(OPEN_FRAME)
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

    fun saveJpeg(negative: Negative, scan: Scan.Ready) = perform(
        origin = negative,
        Task.SaveJpeg,
        failure = { "The JPEG of ${negative.label} wasn't saved. Check free storage and try again." },
    ) {
        withContext(Dispatchers.IO) {
            resolver.publishJpeg("${negative.file.nameWithoutExtension}.jpg", scan.jpeg)
        }
        "JPEG of ${negative.label} saved to the $GALLERY_FOLDER album in Gallery."
    }

    fun exportOriginal(negative: Negative, target: Uri) = perform(
        origin = negative,
        Task.ExportOriginal,
        failure = { "The copy of ${negative.label} failed and may be incomplete. The original is still here." },
    ) {
        withContext(Dispatchers.IO) {
            // Truncate, or replacing a longer file would leave its tail behind the DNG.
            checkNotNull(resolver.openOutputStream(target, "wt")).use { output ->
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

/** The DNG reader words its IllegalArgumentExceptions for people. Other messages are for developers. */
private fun refusal(error: Exception) =
    (error as? IllegalArgumentException)?.message ?: "The file couldn't be read."

/**
 * Renders to the JPEG that Gallery would get and previews that same JPEG. The full-size bitmap
 * never leaves this function, so nothing on screen can leak it or draw it after it is recycled.
 * Cancelling the scope stops it at the next band or step.
 */
private fun CoroutineScope.renderScan(file: File): Scan.Ready {
    val bitmap = NeutralRenderer.render(file) { ensureActive() }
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
    return Scan.Ready(preview.asImageBitmap(), width, height, jpeg)
}
