package com.camapp.probe

import android.database.sqlite.SQLiteException
import com.camapp.probe.queue.CachedScan
import com.camapp.probe.queue.FrameQueue
import com.camapp.probe.queue.Kept
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.queue.Stage
import com.camapp.probe.resources.Phone
import com.camapp.probe.resources.ResourceGate
import com.camapp.probe.resources.ResourceState
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val WATCH_RETRY_MILLIS = 2_000L

/**
 * One change at a time, so that the queue ends up with the last recipe of a photo. Shared by the whole
 * process, as a change can outlive its darkroom, and the next one has to read what it wrote.
 */
private val recipeChanges = Mutex()

/**
 * The darkroom's side of the [queue]: keeps its worker running and speaks of [Recipe]s instead of
 * their text. Works in [scope], which has to be on the main thread. New originals go through [intake],
 * which outlives this. What storage gets in the way of, and nothing else tells the user, goes to
 * [onTrouble]. [render] gets the threads to take, and has to call its last parameter after each band, which
 * rests if the phone is warm.
 */
internal class QueueDesk(
    private val queue: FrameQueue,
    private val intake: Intake,
    phone: Phone,
    private val scope: CoroutineScope,
    render: suspend (File, Recipe, threads: Int, onProgress: (done: Int, total: Int) -> Unit) -> ByteArray,
    private val onTrouble: (String) -> Unit,
) : AutoCloseable {
    private val gate = ResourceGate(phone)
    private val editorOpen = MutableStateFlow(false)
    private val cameraOpen = MutableStateFlow(false)
    private val worker = DevelopmentWorker(queue, gate, editorOpen, cameraOpen) { frame, threads ->
        val recipe = requireNotNull(Recipe.parse(frame.recipe)) { "clicada no longer knows the look of this photo." }
        render(frame.original, recipe, threads, gate.state::restBetweenBands)
    }

    /** The strip, newest first, or null until it has been read. */
    val frames: StateFlow<List<QueueFrame>?> =
        queue.frames.untilStorageWorks().stateIn(scope, SharingStarted.Eagerly, null)

    /** The number that the next original gets, or null until it has been read. */
    val nextFrameNumber: StateFlow<Long?> =
        queue.lastNumber.map { it + 1 }.untilStorageWorks().stateIn(scope, SharingStarted.Eagerly, null)
    val paused: StateFlow<Boolean> =
        queue.paused.untilStorageWorks().stateIn(scope, SharingStarted.Eagerly, false)
    val resources: StateFlow<ResourceState> = gate.state
    val problem: StateFlow<QueueProblem?> = worker.problem

    /** See [Intake.waiting]. */
    val waitingToJoin: StateFlow<Set<File>> get() = intake.waiting

    /** See [Intake.problems]. */
    val captureProblems: StateFlow<List<CaptureProblem>> get() = intake.problems

    init {
        scope.launch { worker.run() }
    }

    fun setVisible(visible: Boolean) {
        gate.setVisible(visible)
        if (visible) intake.retry()
    }

    fun checkResources() {
        gate.refresh()
    }

    /** The queue holds still while a photo is open, as that one renders too. */
    fun setEditing(editing: Boolean) {
        editorOpen.value = editing
    }

    /** The queue goes on while the camera is open, but takes no more threads than on a warm phone. */
    fun setCameraOpen(open: Boolean) {
        cameraOpen.value = open
    }

    fun setPaused(paused: Boolean) = change { queue.setPaused(paused) }

    fun retry() = worker.retry()

    /** Develops the frame of [original] again if it failed, with the recipe it has or else the default one. */
    fun retryFrame(original: File) = change {
        // By now the editor may have given it another recipe, or a scan.
        recipeChanges.withLock {
            queue.frames.first().find { it.original == original && it.stage == Stage.Failed }?.let {
                queue.develop(original, (Recipe.parse(it.recipe) ?: Recipe.starting()).format())
            }
        }
    }

    /** See [Intake.add]. Can be called from any thread, even after the darkroom closed. */
    fun enlistLater(original: File, recipe: Recipe) = intake.add(original, recipe.format())

    /** See [Intake.report]. Can be called from any thread, even after the darkroom closed. */
    fun report(problem: CaptureProblem) = intake.report(problem)

    fun dismissCaptureProblems() = intake.dismissProblems()

    /**
     * Has the queue look at how much space it needs, so that [FrameQueue.hasRoomNow] doesn't have to assume the
     * worst. If storage fails, it still does.
     */
    suspend fun takeStock() {
        unlessStorageFails { queue.hasRoom(0) }
    }

    /** See [Intake.enlist]. */
    suspend fun enlist(original: File, recipe: Recipe): Boolean = intake.enlist(original, recipe.format())

    /** The frame of [original] as the queue has it now, as [frames] may lag behind. Null if storage fails. */
    suspend fun find(original: File): QueueFrame? = unlessStorageFails { queue.find(original) }

    /** The recipe to open [original] with, or null if it has none that still makes sense. */
    suspend fun recipeOf(original: File): Recipe? = recipeChanges.withLock {
        // If storage fails, what was read last beats starting over with the default.
        lastKnown(original)?.let { Recipe.parse(it.recipe) }
    }

    /**
     * The recipe that [original] joined the roll with, whatever became of it since. Null if that isn't known or no
     * longer makes sense. See [QueueFrame.firstRecipe].
     */
    suspend fun firstRecipeOf(original: File): Recipe? = lastKnown(original)?.let { Recipe.parse(it.firstRecipe) }

    private suspend fun lastKnown(original: File): QueueFrame? =
        find(original) ?: frames.value?.find { it.original == original }

    /**
     * Has the queue develop [original] with [recipe] from now on, or what is [queued][Recipe.queued] for it, and keep
     * the [jpeg] that the editor made with it, so that nobody has to make it again. If the [lookIsKnown], the queue
     * should have the recipe already, and a photo that has got another one since is left alone.
     *
     * Whatever is asked for later, such as [dropGrain], also comes later. See [FrameQueue.keepScan].
     *
     * An old scan that only counts because its original is gone stays as it is, with the text that it has. In today's
     * words it would pass for a scan of today, should the original come back. See [CachedScan.isOf].
     */
    suspend fun keep(original: File, recipe: Recipe, jpeg: ByteArray, lookIsKnown: Boolean): Kept =
        recipeChanges.withLock {
            // Off the main thread, but only once locked, or calls could overtake each other.
            withContext(Dispatchers.IO) {
                val queued = recipe.queued.format()
                val made = recipe.format()
                unlessStorageFails {
                    val scan = queue.find(original)?.scan
                    if (scan != null && scan.recipe != made && scan.isOf(recipe, originalGone = !original.isFile)) {
                        Kept.Scan
                    } else {
                        queue.keepScan(original, queued, jpeg, madeWith = made, onlyIfCurrent = lookIsKnown)
                    }
                } ?: Kept.Nothing
            }
        }

    /**
     * Has the photo of [original] open without grain from now on, whatever its look and even before anyone has
     * developed it like that. Returns false if storage fails.
     */
    suspend fun dropGrain(original: File): Boolean = recipeChanges.withLock {
        unlessStorageFails {
            queue.redevelop(original) { frame ->
                // What the photo would open with: its scan if that has grain, or else what it is to be developed with.
                val opening = frame.grainyScan ?: Recipe.parse(frame.recipe)
                opening?.takeIf { it.grain }?.smooth?.format()
            }
            true
        } ?: false
    }

    /** What the finished scan was made with, if that has grain. The queue may never have been asked for it. */
    private val QueueFrame.grainyScan: Recipe?
        get() = scan?.takeIf { stage == Stage.Ready }?.let { Recipe.parse(it.recipe) }?.takeIf { it.grain }

    /**
     * The finished scan of [original] if it has grain, by the queue or the editor. Without one that can be read,
     * [recipeOf] says what to open the photo with. That is smooth if this was of crystals, see [Recipe.queued].
     */
    suspend fun grainScan(original: File): Scan.Ready? = recipeChanges.withLock {
        withContext(Dispatchers.IO) {
            try {
                find(original)?.grainyScan?.let { cachedScan(original, it) }
            } catch (_: OutOfMemoryError) {
                null
            }
        }
    }

    /**
     * The scan that the queue already has of [original] with this [recipe], see [CachedScan.isOf]. If that turns out to
     * be damaged, the queue makes another one later, with the recipe it has for the photo.
     */
    suspend fun cachedScan(original: File, recipe: Recipe): Scan.Ready? = unlessStorageFails {
        var damaged: CachedScan? = null
        val ready = queue.withScan(original) { scan ->
            try {
                if (scan.isOf(recipe, originalGone = !original.isFile)) decodeScan(recipe, scan.jpeg.readBytes()) else null
            } catch (_: IOException) { // Including what ImageDecoder throws.
                damaged = scan
                null
            }
        }
        damaged?.let { queue.invalidateScan(original, it) }
        ready
    }

    /** Lends [original] to [read], and [delete] waits for that. Returns null if the original is gone. */
    suspend fun <T : Any> withOriginal(original: File, read: suspend (File) -> T): T? {
        if (!original.isFile) return null
        return keeping(original, unguarded = { read(original) }) { queue.withOriginal(original, read) }
    }

    /**
     * Has [delete] wait until [use] is done with a photo that is already in memory. Returns null
     * without calling it if the photo has been deleted.
     */
    suspend fun <T : Any> holding(original: File, use: suspend () -> T): T? =
        keeping(original, unguarded = use) { queue.withFrame(original) { use() } }

    /**
     * Calls [guarded], or returns null if [original] has no frame any more. Only if storage keeps the queue
     * from telling, [unguarded] lets the user rescue a copy all the same.
     */
    private suspend fun <T : Any> keeping(
        original: File,
        unguarded: suspend () -> T,
        guarded: suspend () -> T?,
    ): T? {
        val answer = unlessStorageFails { Answer(queue.find(original)) } ?: return unguarded()
        return if (answer.frame == null) null else guarded()
    }

    /** See [FrameQueue.delete]. */
    suspend fun delete(original: File) = queue.delete(original)

    override fun close() = gate.close()

    private fun change(action: suspend () -> Unit) {
        scope.launch {
            unlessStorageFails { action() } ?: onTrouble("clicada couldn't update its photos. Check free storage and try again.")
        }
    }
}

/**
 * Whether this scan can stand for [recipe]. That takes the very same text, as what an earlier version wrote can mean
 * something else by now: its scan may be cut in another way, see [CameraKit.format][format]. But with the
 * [originalGone], nobody can make a better one, so then it is enough that the text still reads as [recipe].
 */
internal fun CachedScan.isOf(recipe: Recipe, originalGone: Boolean): Boolean =
    this.recipe == recipe.format() || originalGone && Recipe.parse(this.recipe) == recipe

/** What a queue with working storage says. Without a [frame], the photo was deleted or is about to be. */
private class Answer(val frame: QueueFrame?)

private fun <T> Flow<T>.untilStorageWorks(): Flow<T> = retryWhen { cause, _ ->
    val storage = cause is IOException || cause is SQLiteException
    if (storage) delay(WATCH_RETRY_MILLIS)
    storage
}

/** Null if a storage error got in the way of [action]. */
internal inline fun <T> unlessStorageFails(action: () -> T): T? = try {
    action()
} catch (_: IOException) {
    null
} catch (_: SQLiteException) {
    null
}
