package com.camapp.probe.queue

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import android.util.Size
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// Provisional, until the space that scans take has been measured on a phone.
private const val BYTES_PER_SCAN = 64L shl 20
private const val SPARE_BYTES = 256L shl 20

/** After this many crashes in a row while developing the same frame, the frame gets the blame. */
private const val MAX_INTERRUPTIONS = 2

/** How far a frame has come. The database stores the names, so changing one takes a migration. */
internal enum class Stage { Waiting, Developing, Ready, Failed }

/** How a call to [FrameQueue.developNext] ended. */
internal enum class DevelopmentOutcome {
    /** The frame has a new scan. */
    Developed,

    /** The frame says why in [QueueFrame.failure], and waits for the user. */
    Failed,

    /** The queue was paused, or the frame was deleted or needs something else now. */
    Stopped,

    /** The render ran out of memory. Its frame has gone to the end of the queue. */
    OutOfMemory,

    /** No frame was waiting, or the queue was already paused. */
    Idle,
}

/** What [FrameQueue.keepScan] has kept. */
internal enum class Kept {
    /** The frame has that scan, or has been deleted. */
    Scan,

    /** The frame has the recipe that goes with the scan, but still has to be developed with it. */
    Look,

    /** The frame is as it was before. */
    Nothing,
}

/** One frame of the strip. To read its files, use [FrameQueue.withOriginal] and [FrameQueue.withScan]. */
internal data class QueueFrame(
    /**
     * What the user calls the frame. No other frame gets it, not even after this one is deleted. But if both the
     * database and its backup are lost, the frames are numbered anew. So only [original] tells which one is meant.
     */
    val number: Long,
    /** Stays with the frame for good. Its name is never used again. */
    val original: File,
    /** Whether [original] is gone, although nobody deleted it here. Only [scan] is left then, if anything. */
    val originalMissing: Boolean,
    /** When [original] was made, in milliseconds since 1970. */
    val modified: Long,
    /** The size of [original] in bytes. */
    val size: Long,
    /** What the frame is to be developed with. The queue compares recipes but never looks inside one. */
    val recipe: String,
    val stage: Stage,
    /** Why development failed, worded for the user. Null unless [stage] is [Stage.Failed]. */
    val failure: String?,
    /**
     * The last finished scan. Unless [stage] is [Stage.Ready], it was made with an earlier recipe. Even
     * then its recipe can be another one than [recipe], if it was [made elsewhere][FrameQueue.keepScan].
     */
    val scan: CachedScan?,
    /** What the frame joined the strip with. That never changes, whatever becomes of [recipe]. */
    val firstRecipe: String = recipe,
)

/** A finished scan. Its files go away once a newer scan of the same frame is ready. */
internal data class CachedScan(
    val recipe: String,
    val width: Int,
    val height: Int,
    val jpeg: File,
    val thumbnail: File,
)

/** The recipes that the app kept beside its originals before there was a queue. */
internal interface OldRecipes {
    fun find(original: File): String?

    /** Forgets all of them. Doesn't fail, as one that stays behind does no harm. */
    fun clear()
}

/**
 * The strip of frames, and the queue that develops them one at a time. Both outlive the process.
 *
 * Whatever is used first also recovers from how the last process ended: it numbers originals that
 * have no frame yet, finishes deletions and sends an interrupted render back to the queue. Only
 * [delete] ever removes an original. The recipe of a frame is kept here and nowhere else. An original
 * that recovery finds without a frame gets the one in its [note][RecipeNotes], or else in [oldRecipes], or
 * else the [defaultRecipe]. Notes and old recipes are gone once the frames have them.
 *
 * If the database gets corrupt or lost, the frames come back from its [backup], with their numbers, recipes and
 * finished scans. A corrupt one is set aside, and whatever was being asked for is done after that. Without a
 * backup the numbers can change, so every call goes by the original of its frame.
 *
 * Calls can come from any thread. A change that has begun is completed even if its caller is
 * cancelled. When the phone's storage is full or broken, any call can throw and [frames] can fail.
 *
 * Use [of]. A second queue for the same [originals] would take the first one's render for a crash.
 */
internal class FrameQueue(
    database: QueueDatabase,
    private val originals: File,
    private val defaultRecipe: String,
    private val oldRecipes: OldRecipes? = null,
    private val scans: ScanFiles = ScanFiles(File(originals, "queue/scans")),
    private val backup: QueueBackup = QueueBackup(File(originals, "queue/backup.txt")),
    private val freeBytes: () -> Long = { originals.usableSpace },
) {
    /** Changes only under [changes], when a corrupt one is replaced. */
    private val databases = MutableStateFlow(database)
    private val dao get() = databases.value.queue()
    private val notes = RecipeNotes(originals)
    private val lane = Mutex()
    private val changes = Mutex()
    private var recovered = false

    /**
     * What [ensureRegistered] was asked to give the originals that have no frame yet, by their names. If
     * storage failed then, it may be the recovery during some other call that finds them.
     */
    private val requested = ConcurrentHashMap<String, String>()

    /** Whether a deletion has failed halfway, so that the next change tries again. */
    private var deletionsPending = false

    /**
     * Whether a job has ended in an error, in which case its frame may still count as developing. Set
     * only in [lane] after the job, and cleared before the next one claims a frame. So while it is
     * set, nothing is really developing.
     */
    @Volatile private var jobUnsettled = false

    /**
     * Guards [readers] and [retired], so that a reader can leave while the queue is busy. It can be taken under
     * [changes], but never the other way around: nothing that suspends or takes a while belongs in it.
     */
    private val leases = Any()

    /**
     * The frames being read, each as it was when its reader got it. Changes only under [leases]. A reader is only
     * added under [changes] too, so none can come in between while a change looks at them.
     */
    private val readers = MutableStateFlow(emptyMap<Any, FrameRow>())

    /** The scans that [store] is writing, which no frame has yet. A recovery can come in between. */
    private val arriving: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Scans that no frame has any more, and that go away with their last reader. One stays in here until its files
     * are gone, so that a recovery in between doesn't count on them. Changes only under [leases].
     */
    private val retired = mutableSetOf<String>()

    /**
     * How many frames still need space for a scan, as of the last change. Null as long as that isn't known:
     * before the recovery, and after an error of the database.
     */
    @Volatile private var unfinished: Int? = null

    /** The strip, newest first. */
    val frames: Flow<List<QueueFrame>> = observe { it.observe() }.map { rows -> rows.map(::describe) }

    /** The highest number that a frame ever had, even if that is deleted by now, or 0 before the first one. */
    val lastNumber: Flow<Long> = observe { dao -> dao.observeHighest().map { dao.lastNumber() } }

    /** Whether the user has paused the queue. */
    val paused: Flow<Boolean> = observe { it.observePaused() }

    /**
     * Whether there is space for another original of up to [bytes], besides what the unfinished scans
     * and its own will need. Ask before writing one, so that a refusal doesn't use up a number.
     */
    suspend fun hasRoom(bytes: Long): Boolean = exclusively {
        unfinished = dao.countUnfinished()
        hasRoomNow(bytes)
    }

    /**
     * Like [hasRoom], but doesn't wait for changes that are under way, as the shutter can't. While it isn't
     * known how many scans are unfinished, this keeps space for one of every original.
     */
    fun hasRoomNow(bytes: Long): Boolean {
        // Those that storage keeps off the strip will need a scan too.
        val expected = unfinished?.plus(requested.size) ?: listOriginals()?.size ?: return false
        return freeBytes() >= bytes + BYTES_PER_SCAN * (expected + 1) + SPARE_BYTES
    }

    /**
     * Gives a committed original the next number and a place at the end of the queue, to be developed
     * with [recipe], unless it has them already. So this can be repeated: a frame keeps its recipe, and
     * one whose original was missing goes on. If the app dies before this returns, the next launch does
     * it, but as if there was no [recipe]. So one that matters has to be in a [note][RecipeNotes] too.
     *
     * Returns null if the file is gone or its frame is being deleted.
     */
    suspend fun ensureRegistered(original: File, recipe: String? = null): QueueFrame? {
        check(original.parentFile == originals) { "${original.name} isn't a private original." }
        if (recipe != null) requested[original.name] = recipe // Before the recovery that this may begin with.
        return changing {
            if (original.isFile) {
                val known = dao.findFile(original.name)
                if (known?.missing == true) dao.update(known.copy(missing = false))
                if (!dao.hasFile(original.name)) admit(listOf(original))
            }
            dao.findFile(original.name)?.let(::describe).also { requested -= original.name }
        }
    }

    /** The frame of [original] as it is now, or null if there is none or it is being deleted. */
    suspend fun find(original: File): QueueFrame? = exclusively { dao.findFile(original.name)?.let(::describe) }

    /**
     * Sends a frame to the end of the queue, to change its recipe or to retry it after a failure. The
     * strip stays in order. Asking for what is already there or on its way changes nothing, and going
     * back to the recipe of the last scan makes the frame ready at once. A scan that was
     * [made elsewhere][keepScan] with another recipe is not what is asked for, so it only stays until there
     * is one with [recipe]. If the original is missing, the request holds for when it comes back.
     */
    suspend fun develop(original: File, recipe: String) = changing {
        dao.findFile(original.name)?.let { request(it, recipe) }
        Unit
    }

    /**
     * Gives the frame of [original] this [recipe] and makes [jpeg] its scan, as if the queue had developed
     * it, although it was [made with another recipe][madeWith] elsewhere. So if the scan ever gets lost, the
     * queue develops the frame with [recipe]. Both change in one step: not even a crash leaves a frame that
     * waits for a render which nobody needs.
     *
     * If only the scan can't be stored, the frame still gets the recipe, and keeps the scan it had until it
     * is developed again. A frame that gets another recipe in the meantime is left alone. With
     * [onlyIfCurrent], so is one that doesn't have this [recipe] already. Throws if storage fails altogether,
     * and then the frame is as it was.
     */
    suspend fun keepScan(
        original: File,
        recipe: String,
        jpeg: ByteArray,
        madeWith: String = recipe,
        onlyIfCurrent: Boolean = false,
    ): Kept {
        // Asked before anything is written too. That also gets the recovery out of the way, which would
        // sweep up a scan that belongs to no frame yet.
        val before = exclusively { dao.findFile(original.name) } ?: return Kept.Scan
        // Without its original, a frame can't become any more ready than that.
        val settled = before.missing || before.recipe == recipe
        if (settled && describe(before).run { stage == Stage.Ready && scan?.recipe == madeWith }) return Kept.Scan
        val expected = if (onlyIfCurrent) recipe else before.recipe
        if (before.recipe != expected) return Kept.Nothing

        try {
            var deleted = false
            val stored = store(UUID.randomUUID().toString(), jpeg, madeWith) {
                val row = dao.findFile(original.name)
                deleted = row == null
                row?.takeIf { it.recipe == expected }?.copy(recipe = recipe)
            }
            return if (stored || deleted) Kept.Scan else Kept.Nothing
        } catch (_: IOException) {
        } catch (_: SQLiteException) {
        } catch (_: OutOfMemoryError) { // The thumbnail didn't fit.
        }
        return changing {
            val row = dao.findFile(original.name)
            when {
                row == null -> Kept.Scan
                row.recipe != expected -> Kept.Nothing
                else -> {
                    request(row, recipe)
                    Kept.Look
                }
            }
        }
    }

    /**
     * Has the frame of [original] developed again if it is ready with a scan, and [instead] returns a recipe to
     * replace the one it was made with. The scan stays until then. Looking and changing are one step, so no
     * other scan can take its place in between.
     */
    suspend fun redevelop(original: File, instead: (madeWith: String) -> String?) = changing {
        val row = dao.findFile(original.name) ?: return@changing
        val scan = describe(row).takeIf { it.stage == Stage.Ready }?.scan ?: return@changing
        instead(scan.recipe)?.let { request(row, it) }
        Unit
    }

    /**
     * Keeps the frame of [original] while [use] works with what it has already read of it: until that returns,
     * [delete] waits. Returns null without calling it if the frame is gone or being deleted. Don't
     * delete the frame in [use].
     */
    suspend fun <T : Any> withFrame(original: File, use: suspend (QueueFrame) -> T?): T? = reading(original, use)

    /** Like [withFrame], but lends the original to [read]. Also returns null if that is missing. */
    suspend fun <T : Any> withOriginal(original: File, read: suspend (File) -> T): T? =
        reading(original) { frame -> if (frame.originalMissing) null else read(frame.original) }

    /**
     * Like [withFrame], but for the last finished scan. Its files stay until [read] returns, even if
     * a newer scan replaces it. Check its recipe if that matters.
     */
    suspend fun <T : Any> withScan(original: File, read: suspend (CachedScan) -> T?): T? =
        reading(original) { frame -> frame.scan?.let { read(it) } }

    /**
     * Gives up a scan that turned out to be [damaged], so that its frame is developed again. Changes
     * nothing if the frame has another scan by now.
     */
    suspend fun invalidateScan(original: File, damaged: CachedScan) = changing {
        val row = dao.findFile(original.name)
        val scan = row?.scan
        if (scan != null && describe(row).scan == damaged) {
            dao.update(row.copy(scan = null, stage = if (row.stage == Stage.Ready) Stage.Waiting else row.stage))
            retire(scan.id)
        }
    }

    /**
     * Deletes the [original] and its scan for good, so ask the user first. Waits for [withFrame] and
     * its kin to finish with the frame, and changes nothing if it is cancelled before that.
     *
     * Throws an IOException if the original can't be deleted. The frame has left the strip even then,
     * and later calls to the queue, or the next launch, try to complete it.
     */
    suspend fun delete(original: File) {
        while (!deleteUnlessRead(original.name)) readers.first { !it.reads(original.name) }
    }

    private suspend fun deleteUnlessRead(file: String): Boolean = changing {
        if (synchronized(leases) { readers.value.reads(file) }) return@changing false
        dao.findFile(file)?.let {
            deletionsPending = true // Before the update, which can fail and still go through.
            dao.update(it.copy(deleting = true, job = null))
        }
        finishDeletions()[file]?.let { throw IOException("The photo couldn't be deleted completely.", it) }
        true
    }

    private fun Map<Any, FrameRow>.reads(file: String) = values.any { it.file == file }

    /** Stays in force until it is changed again, even after a restart. */
    suspend fun setPaused(paused: Boolean) = changing { dao.set(Control(paused = paused)) }

    /**
     * Develops the frame that has waited longest. Call it again until it returns
     * [DevelopmentOutcome.Idle], and from then on whenever [frames] or [paused] changes.
     *
     * [render] turns the original into a JPEG on a background thread. If it throws, only that frame
     * fails, and the message of an IllegalArgumentException is shown to the user. An OutOfMemoryError
     * says more about the phone than about the frame, so that one is developed again after the others.
     * It is up to the caller to stop trying.
     *
     * It is cancelled when the queue is paused, or the frame is deleted or gets another recipe. Cancel
     * the caller to stop for any other reason. A frame stopped like that keeps its place in the queue.
     */
    suspend fun developNext(render: suspend (QueueFrame) -> ByteArray): DevelopmentOutcome = lane.withLock {
        val job = UUID.randomUUID().toString()
        try {
            developNext(job, render)
        } catch (e: Throwable) {
            jobUnsettled = true
            throw e
        }
    }

    private suspend fun developNext(job: String, render: suspend (QueueFrame) -> ByteArray): DevelopmentOutcome {
        try {
            val row = exclusively {
                dao.next()?.copy(stage = Stage.Developing, job = job)?.also { dao.update(it) }
            } ?: return DevelopmentOutcome.Idle
            return attempt(job) { render(describe(row)) }
        } catch (_: CancellationException) {
            // Needed even if that hit the claim above, which may have gone through all the same.
            settle(job) { it.copy(stage = Stage.Waiting) }
            currentCoroutineContext().ensureActive()
            return DevelopmentOutcome.Stopped
        }
    }

    /** Ends [job] in every case but a cancellation. */
    private suspend fun attempt(job: String, render: suspend () -> ByteArray): DevelopmentOutcome {
        var developed = false
        val failure = try {
            val jpeg = whileWanted(job, render)
            developed = true
            // By now the frame may have been deleted, or need something else.
            val stored = store(job, jpeg) { dao.findJob(job) }
            return if (stored) DevelopmentOutcome.Developed else DevelopmentOutcome.Stopped
        } catch (e: CancellationException) {
            throw e
        } catch (_: OutOfMemoryError) {
            // To the end, or a photo that never fits would hold up all the others.
            settle(job) { it.copy(stage = Stage.Waiting, position = dao.tail()) }
            return DevelopmentOutcome.OutOfMemory
        } catch (e: Exception) {
            if (developed) "The finished photo couldn't be stored. Check free storage and try again."
            else (e as? IllegalArgumentException)?.message ?: "The file couldn't be read."
        }
        val failed = settle(job) { it.copy(stage = Stage.Failed, failure = failure) }
        return if (failed) DevelopmentOutcome.Failed else DevelopmentOutcome.Stopped
    }

    private suspend fun whileWanted(job: String, render: suspend () -> ByteArray): ByteArray = coroutineScope {
        val rendering = async(Dispatchers.Default) {
            try {
                render()
            } catch (e: Throwable) {
                ensureActive() // A render can fail in its own way because it was cancelled.
                throw e
            }
        }
        val watch = launch {
            // If the database gets replaced, the job is gone with it, and the frame waits again.
            observe { it.observeWanted(job) }.first { wanted -> !wanted }
            rendering.cancel()
        }
        rendering.await().also { watch.cancel() }
    }

    /**
     * Stores [jpeg] under the new [id], as the scan of the frame that [find] returns once it is written. What
     * [find] has changed about the frame is stored in the same step. Unless there is a [recipe], the scan was
     * made with that of the frame. Returns false without a frame, and leaves no files behind then.
     */
    private suspend fun store(
        id: String,
        jpeg: ByteArray,
        recipe: String? = null,
        find: suspend () -> FrameRow?,
    ): Boolean = withContext(Dispatchers.IO + NonCancellable) {
        var stored = false
        arriving += id
        try {
            val size = scans.write(id, jpeg) // Before the lock, as a new photo may be waiting for that.
            changing {
                stored = false // Unless this is the second try, it already is.
                find()?.let {
                    val scan = ScanRow(id, recipe ?: it.recipe, size.width, size.height)
                    val ready = it.copy(stage = Stage.Ready, failure = null, interruptions = 0, scan = scan)
                    dao.update(ready.copy(job = null)) // Which also stops any other render of the frame.
                    stored = true
                    it.scan?.let { old -> retire(old.id) }
                }
            }
        } finally {
            if (!stored) scans.remove(id)
            arriving -= id
        }
        stored
    }

    /** Ends [job] by making [change] to its frame. Returns false if it is no longer the job of one. */
    private suspend fun settle(job: String, change: suspend (FrameRow) -> FrameRow): Boolean = changing {
        val row = dao.findJob(job) ?: return@changing false
        dao.update(change(row).copy(job = null))
        true
    }

    private suspend fun <T : Any> reading(original: File, read: suspend (QueueFrame) -> T?): T? {
        val reader = Any()
        try {
            val row = exclusively {
                dao.findFile(original.name)?.also { row -> synchronized(leases) { readers.value += reader to row } }
            } ?: return null
            return read(describe(row))
        } finally {
            // Also needed if a cancellation hit the above. Can't fail, or deletions would wait forever. Nor does it
            // wait for the changes, or a busy queue would hold up whoever is done reading.
            val unused = synchronized(leases) {
                readers.value -= reader
                unusedRetired()
            }
            if (unused.isNotEmpty()) withContext(Dispatchers.IO + NonCancellable) { discard(unused) }
        }
    }

    /** Removes a scan that no frame has any more, or leaves that to its last reader. */
    private fun retire(id: String) = discard(synchronized(leases) {
        retired += id
        unusedRetired()
    })

    /** The [retired] scans that nobody reads any more. Call it under [leases], and [discard] them after that. */
    private fun unusedRetired(): Set<String> = retired - borrowed()

    /** The scans that are being read. Call it under [leases]. */
    private fun borrowed(): Set<String> = readers.value.values.mapNotNullTo(mutableSetOf()) { it.scan?.id }

    private fun discard(unused: Set<String>) {
        unused.forEach(scans::remove)
        synchronized(leases) { retired -= unused }
    }

    /**
     * Returns the scans that are being read although a recovery leaves them without a frame, as none of them is in
     * [current]. From now on, each of them goes away with its last reader.
     */
    private fun retireBorrowed(current: Set<String>): Set<String> = synchronized(leases) {
        (borrowed() - current).also { retired += it }
    }

    /**
     * The size of a scan for its frame to keep after a recovery, or null if there is no whole one. An outdated
     * backup can bring back one that was [retired]. It is taken out of there if a reader still holds on to it.
     * Otherwise its files are about to go.
     */
    private fun reclaim(id: String): Size? {
        synchronized(leases) {
            if (id in retired && id !in borrowed()) return null
            retired -= id
        }
        return scans.measure(id)
    }

    private suspend fun admit(files: List<File>) {
        originals.syncDirectory() // Or a power cut could take back the rename of a file that has a frame.
        val tail = dao.tail()
        dao.insert(files.mapIndexed { index, file ->
            FrameRow(
                file = file.name,
                modified = file.lastModified(),
                size = file.length(),
                recipe = requested[file.name] ?: notes.find(file) ?: oldRecipes?.find(file) ?: defaultRecipe,
                position = tail + index,
            )
        })
        backUp()
        files.forEach {
            requested -= it.name
            notes.forget(it) // Not before, or a crash or a corrupt database would lose what it says.
        }
    }

    private suspend fun request(row: FrameRow, recipe: String) {
        val underWay = row.stage == Stage.Waiting || row.stage == Stage.Developing
        val settled = row.copy(recipe = recipe, failure = null, job = null, interruptions = 0)
        when {
            row.scan?.recipe == recipe -> dao.update(settled.copy(stage = Stage.Ready))
            underWay && row.recipe == recipe -> {}
            else -> dao.update(settled.copy(stage = Stage.Waiting, position = dao.tail()))
        }
    }

    /** Returns what went wrong for each original whose frame couldn't be erased, by its name. The others are gone. */
    private suspend fun finishDeletions(): Map<String, Exception> {
        val failures = mutableMapOf<String, Exception>()
        for (row in dao.deleting()) {
            try {
                erase(row)
            } catch (e: Exception) {
                if (databases.value.isCorrupt(e)) throw e // That isn't about this frame.
                failures[row.file] = e
            }
        }
        deletionsPending = failures.isNotEmpty()
        return failures
    }

    /** Removes what a frame marked as deleting still has, and the row last so that this can be repeated. */
    private suspend fun erase(row: FrameRow) {
        row.scan?.let { scans.remove(it.id) }
        val original = File(originals, row.file)
        if (!original.delete() && original.exists()) throw IOException("Can't delete ${original.name}.")
        originals.syncDirectory() // Or a power cut could bring the file back, and it would count as new.
        dao.delete(row.number)
    }

    private suspend fun recover() {
        val files = listOriginals() ?: throw IOException("Can't list the originals.") // Don't take them all for missing.
        restore()
        val (deleting, rows) = dao.all().partition { it.deleting }
        finishDeletions()

        val names = files.mapTo(mutableSetOf()) { it.name }
        val current = rows.map { afterRestart(it, hasOriginal = it.file in names) }
        dao.update(current - rows.toSet())

        val known = (deleting + rows).mapTo(mutableSetOf()) { it.file }
        val unregistered = files.filter { it.name !in known }
        if (unregistered.isNotEmpty()) {
            admit(unregistered.sortedWith(compareBy({ it.lastModified() }, { it.name })))
        }
        oldRecipes?.clear() // By now the frames have them. The rest are of photos that were deleted.
        notes.sweep(registered = known + unregistered.map { it.name }) // What a crash has left behind.
        val kept = current.mapNotNullTo(mutableSetOf()) { it.scan?.id }
        scans.sweep(keep = kept + retireBorrowed(kept), arriving)
        backUp() // Also the first one, for a database from before there were any.
    }

    private fun listOriginals(): List<File>? = originals.listFiles { file -> file.extension == "dng" }?.toList()

    /** Brings back what is only left in the [backup], if the database is another one than that was made of. */
    private suspend fun restore() {
        val kept = backup.read() ?: return
        val last = dao.lastNumber()
        // The same one knows every number that it gave out, and before the first one whether it was ever paused.
        if (last >= kept.last && (last > 0 || dao.hasControl())) return
        val rows = dao.all()
        val lost = kept.frames.filter { frame -> rows.none { it.number == frame.number || it.file == frame.file } }
        val tail = dao.tail()
        val restored = lost.mapIndexed { index, frame ->
            val scan = frame.scan?.let { (id, recipe) ->
                scans.measure(id)?.let { ScanRow(id, recipe, it.width, it.height) }
            }
            frame.toRow(tail + index, scan)
        }
        dao.restore(restored, kept.last, kept.paused)
    }

    /**
     * Brings the [backup] up to date. If storage gets in the way, that has to wait for the next change, as this
     * one is safe in the database. That isn't so if the database is corrupt, and then this throws and leaves the
     * [backup] as it is.
     */
    private suspend fun backUp() {
        unfinished = unlessStorageFails { dao.countUnfinished() } // The last count may be from before the change.
        unlessStorageFails {
            val inOrder = dao.all().sortedBy { it.position }.map { it.toSnapshot() }
            val snapshot = QueueSnapshot(dao.lastNumber(), dao.isPaused(), inOrder)
            // Frames can be missing from what was read then, even if reading it has thrown nothing.
            if (databases.value.corrupt) throw SQLiteDatabaseCorruptException("Not fit for a backup.")
            backup.write(snapshot)
        }
    }

    /** What [action] returns, or null if storage gets in its way. Still throws if the database is corrupt. */
    private inline fun <T> unlessStorageFails(action: () -> T): T? = try {
        action()
    } catch (e: IOException) {
        if (databases.value.isCorrupt(e)) throw e
        null
    } catch (e: SQLiteException) {
        if (databases.value.isCorrupt(e)) throw e
        null
    }

    /** What to make of [row], given that nothing is working on it any more. */
    private fun afterRestart(row: FrameRow, hasOriginal: Boolean): FrameRow {
        // The app can die after a scan is finished but before its frame says so.
        val finished = row.job?.let { id ->
            reclaim(id)?.let { ScanRow(id, row.recipe, it.width, it.height) }
        }
        val scan = finished ?: row.scan?.takeIf { reclaim(it.id) != null }
        val idle = row.copy(job = null, missing = !hasOriginal, scan = scan)
        return when {
            scan?.recipe == row.recipe -> idle.copy(stage = Stage.Ready, failure = null, interruptions = 0)
            row.stage == Stage.Ready && scan != null -> idle // The scan was made elsewhere.
            row.stage == Stage.Ready -> idle.copy(stage = Stage.Waiting) // Its scan is damaged or gone.
            row.stage != Stage.Developing -> idle
            row.interruptions + 1 < MAX_INTERRUPTIONS ->
                idle.copy(stage = Stage.Waiting, interruptions = row.interruptions + 1)
            else -> idle.copy(
                stage = Stage.Failed,
                failure = "clicada stopped unexpectedly each time it developed this photo.",
            )
        }
    }

    private fun describe(row: FrameRow): QueueFrame {
        val frame = QueueFrame(
            number = row.number,
            original = File(originals, row.file),
            originalMissing = row.missing,
            modified = row.modified,
            size = row.size,
            recipe = row.recipe,
            stage = row.stage,
            failure = row.failure,
            scan = row.scan?.let {
                CachedScan(it.recipe, it.width, it.height, scans.jpegFile(it.id), scans.thumbnailFile(it.id))
            },
            firstRecipe = row.firstRecipe ?: row.recipe,
        )
        return when {
            !row.missing -> frame
            // There won't be another scan for now, so settle for the recipe of this one.
            row.scan != null -> frame.copy(recipe = row.scan.recipe, stage = Stage.Ready, failure = null)
            else -> frame.copy(stage = Stage.Failed, failure = "The original is no longer on this phone.")
        }
    }

    /**
     * What [query] finds in whichever database is in use. If that turns out to be corrupt, this has it replaced
     * and goes on with the next one, or fails if it can't be replaced.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> observe(query: (QueueDao) -> Flow<T>): Flow<T> = databases.flatMapLatest { database ->
        flow {
            exclusively {} // Recovers first, or this would show what the last process was doing.
            emitAll(query(database.queue()).catch {
                // Or another call has found that out, and closed it in the middle of the query.
                if (!database.isCorrupt(it)) throw it
                if (databases.value === database) exclusively {}
            })
        }
    }.distinctUntilChanged()

    /** Like [exclusively], for whatever the [backup] has to know of. */
    private suspend fun <T> changing(change: suspend () -> T): T = exclusively {
        val result = try {
            change()
        } catch (e: Throwable) {
            // It may have changed something all the same. But a corrupt database must not replace a good backup.
            if (!databases.value.isCorrupt(e)) backUp()
            throw e
        }
        backUp()
        result
    }

    /**
     * Runs one change at a time, never before recovery, and always to its end. A [change] that finds the
     * database to be corrupt is made again in the one that replaces it, so it has to stand being repeated.
     */
    private suspend fun <T> exclusively(change: suspend () -> T): T = locked {
        if (databases.value.corrupt) replaceDatabase()
        try {
            prepare()
            change()
        } catch (e: Exception) { // Not only an SQLiteException, see CorruptionWatch.
            if (!databases.value.isCorrupt(e)) throw e
            replaceDatabase()
            prepare()
            change()
        }
    }

    private fun replaceDatabase() {
        recovered = false
        unfinished = null
        databases.value = databases.value.replace()
    }

    private suspend fun prepare() {
        if (!recovered) {
            recover()
            recovered = true
            jobUnsettled = false // An earlier attempt to recover may have failed in developNext.
        } else {
            catchUp()
        }
    }

    /** Completes what storage errors have interrupted since the recovery. */
    private suspend fun catchUp() {
        if (jobUnsettled) {
            dao.resetDeveloping()
            jobUnsettled = false
        }
        if (deletionsPending) finishDeletions()
        if (unfinished == null) unfinished = dao.countUnfinished()
    }

    private suspend fun <T> locked(action: suspend () -> T): T =
        withContext(Dispatchers.IO + NonCancellable) { changes.withLock { action() } }

    private fun close() = databases.value.close()

    companion object {
        private val queues = mutableMapOf<File, FrameQueue>()

        /**
         * The only queue of this app, however many screens or view models ask for it. All of them have
         * to give the same [defaultRecipe], so it can't be a setting: a photo that is to start with
         * something else brings that to [ensureRegistered]. Only the [oldRecipes] of the first call are used.
         */
        fun of(context: Context, defaultRecipe: String, oldRecipes: OldRecipes? = null): FrameQueue = synchronized(queues) {
            val app = context.applicationContext // The queue outlives any screen.
            val originals = app.noBackupFilesDir
            val queue = queues.getOrPut(originals) {
                FrameQueue(QueueDatabase.open(app, originals), originals, defaultRecipe, oldRecipes)
            }
            require(queue.defaultRecipe == defaultRecipe) { "The queue already has another default recipe." }
            queue
        }

        /** For tests: closes the queue that [of] made for [context], if any. Nothing may use it any more. */
        fun forget(context: Context) = synchronized(queues) {
            queues.remove(context.applicationContext.noBackupFilesDir)?.close()
        }
    }
}
