package com.camapp.probe.render

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructTimespec
import android.util.LruCache
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest

/** How long a file has to be left alone before its seed is kept. No clock of a file system is coarser. */
internal const val SETTLED_MILLIS = 2_000L

private const val KEPT_SEEDS = 16
private const val CHUNK_BYTES = 1 shl 20

/**
 * Finds the seed of the crystals of a file: the start of its SHA-256, so a negative keeps its crystals wherever it
 * is copied to. Reading all of a file for that takes a while, so this keeps the seeds of the last ones.
 *
 * [now] is the clock that files get their times from. Can be used from any thread.
 */
internal class CrystalSeeds(private val now: () -> Long = System::currentTimeMillis) {
    private val kept = LruCache<FileState, Long>(KEPT_SEEDS)

    /** The seed of [dng]. Calls [checkActive] before each part that it has to read. It can throw to stop that. */
    fun of(dng: ParcelFileDescriptor, checkActive: () -> Unit): Long {
        val state = dng.state() ?: return dng.readSeed(checkActive)
        kept.get(state)?.let { return it }
        // From before the reading, so whatever is written from here on gives the file another state. Right after
        // a change it might not, as a second one can come within the same tick of the clock.
        val settled = now() - state.changedMillis >= SETTLED_MILLIS
        return dng.readSeed(checkActive).also { if (settled) kept.put(state, it) }
    }
}

/**
 * Tells a file from every other one, and from itself before a change. Nobody can set [changed], unlike the time
 * when it was [modified].
 */
private data class FileState(
    val device: Long,
    val inode: Long,
    val size: Long,
    val modified: StructTimespec,
    val changed: StructTimespec,
) {
    val changedMillis get() = changed.tv_sec * 1_000 + changed.tv_nsec / 1_000_000
}

/** Of the file that is open here, whatever its path leads to by now. Null if the system won't say. */
private fun ParcelFileDescriptor.state(): FileState? = try {
    with(Os.fstat(fileDescriptor)) { FileState(st_dev, st_ino, st_size, st_mtim, st_ctim) }
} catch (_: ErrnoException) {
    null
}

private fun ParcelFileDescriptor.readSeed(checkActive: () -> Unit): Long {
    val digest = MessageDigest.getInstance("SHA-256")
    val chunk = ByteArray(CHUNK_BYTES)
    var offset = 0L
    while (true) {
        checkActive()
        val length = try {
            // Neither this nor the engine uses the file's position, so nobody has to put it back.
            Os.pread(fileDescriptor, chunk, 0, chunk.size, offset)
        } catch (failure: ErrnoException) {
            // A signal got in the way, so nothing was read. The render may have been abandoned meanwhile.
            if (failure.errno == OsConstants.EINTR) continue
            throw IOException(failure.message, failure)
        }
        if (length == 0) break
        digest.update(chunk, 0, length)
        offset += length
    }
    return ByteBuffer.wrap(digest.digest()).long
}
