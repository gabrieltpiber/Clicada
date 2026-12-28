package com.camapp.probe.render

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Hears how many bands of a render are in its bitmap.
 *
 * The engine looks up `com/camapp/probe/render/RenderProgress.onProgress(II)V` by name through JNI. If
 * minification is ever enabled, R8 needs a rule to keep both names.
 */
internal fun interface RenderProgress {
    fun onProgress(done: Int, total: Int)
}

/**
 * Develops a Camera2 DNG into an upright sRGB scan of its default crop, plain or in the [Look] of a
 * film. The work is done by the Rust engine in engine/.
 *
 * A file that is damaged or needs something that isn't supported fails with an
 * IllegalArgumentException whose message can be shown, and one that can't be read with an IOException.
 */
internal object NeutralRenderer {
    /** Leaves cores for the camera and the screen. */
    const val DEFAULT_THREADS = 3

    /** The most that the engine takes, which has the same number in engine/android/src/film.rs. */
    const val MAX_THREADS = 8

    private const val SEED_CHUNK_BYTES = 1 shl 20

    init {
        System.loadLibrary("clicada_engine_android")
    }

    /**
     * Refuses whatever a neutral [render] would, without developing a single row. Film can still
     * refuse the file, as it also depends on the camera's ColorMatrix.
     */
    fun check(file: File) {
        file.openToRead().use { it.measure(Look.Neutral, Adjustments(), grain = false) }
    }

    /** Renders [Look.Neutral]. Calls [checkActive] before placing each band. It can throw to abandon the render. */
    fun render(file: File, checkActive: () -> Unit = {}): Bitmap =
        render(file, Look.Neutral, checkActive = checkActive)

    /**
     * Renders [look], with every crystal of the film if it is to have [grain]. That takes far longer
     * and needs a photo of at least 1000 pixels on the long side. The same file always gets the same
     * crystals, whatever the [adjustments]. [Look.Neutral] isn't film, so it never has any and ignores
     * the adjustments.
     *
     * Film develops on so many [threads], from 1 to [MAX_THREADS] and with this one among them. Their
     * number changes no pixel. [Look.Neutral] only ever takes this one.
     *
     * Calls [checkActive] on this thread, at least once for each band and more often on film. After each
     * band it calls [onProgress] on this thread too, with how many are done and how many there are in
     * all. The last call has done equal to total. The first can take a while with [grain], as the file is
     * read for its seed before. Either can throw to abandon the render.
     */
    fun render(
        file: File,
        look: Look,
        grain: Boolean = false,
        adjustments: Adjustments = Adjustments(),
        threads: Int = DEFAULT_THREADS,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        checkActive: () -> Unit = {},
    ): Bitmap = develop(file, look, grain, adjustments, region = null, threads, onProgress, checkActive)

    /**
     * Renders no more than a [region] of the upright scan that [render] makes of the same file, with
     * the same pixels and the same crystals. The bitmap is as large as the region. Fails with an
     * IllegalArgumentException if the region leaves the scan.
     *
     * Takes [threads] and calls [onProgress] and [checkActive] like [render]. The bands are those of the
     * region.
     */
    fun renderRegion(
        file: File,
        look: Look,
        grain: Boolean = false,
        adjustments: Adjustments = Adjustments(),
        region: Region,
        threads: Int = DEFAULT_THREADS,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        checkActive: () -> Unit = {},
    ): Bitmap = develop(file, look, grain, adjustments, region, threads, onProgress, checkActive)

    /** Develops the whole scan if there is no [region]. */
    private fun develop(
        file: File,
        look: Look,
        grain: Boolean,
        adjustments: Adjustments,
        region: Region?,
        threads: Int,
        onProgress: (done: Int, total: Int) -> Unit,
        checkActive: () -> Unit,
    ): Bitmap {
        require(threads in 1..MAX_THREADS) { "A photo develops on 1 to $MAX_THREADS threads, not $threads." }
        return file.openToRead().use { dng ->
            val hasCrystals = grain && look.film
            // Refuses a photo too small for crystals before the whole file is read for their seed.
            val size = dng.measure(look, adjustments, hasCrystals)
            val scan = Region(0, 0, width = (size ushr 32).toInt(), height = size.toInt())
            val part = region ?: scan
            // Nor does a region outside the photo need a seed, or a bitmap that could be of any size.
            part.requireFits(scan.width, scan.height)
            val seed = if (hasCrystals) dng.crystalSeed(checkActive) else 0L
            val bitmap = Bitmap.createBitmap(part.width, part.height, Bitmap.Config.ARGB_8888)
            try {
                with(adjustments) {
                    developRegion(
                        dng.fd, bitmap, look.id, stops, kelvin, glow, lift, hasCrystals, seed,
                        part.left, part.top, part.width, part.height, threads, checkActive, onProgress,
                    )
                }
            } catch (failure: Throwable) {
                bitmap.recycle()
                throw failure
            }
            bitmap
        }
    }

    private fun File.openToRead() = ParcelFileDescriptor.open(this, ParcelFileDescriptor.MODE_READ_ONLY)

    private fun ParcelFileDescriptor.measure(look: Look, adjustments: Adjustments, grain: Boolean): Long =
        with(adjustments) { measure(fd, look.id, stops, kelvin, glow, lift, grain) }

    /** The start of the file's SHA-256, so a negative keeps its crystals wherever it is copied to. */
    private fun ParcelFileDescriptor.crystalSeed(checkActive: () -> Unit): Long {
        val digest = MessageDigest.getInstance("SHA-256")
        val chunk = ByteArray(SEED_CHUNK_BYTES)
        var offset = 0L
        while (true) {
            checkActive()
            val length = try {
                // Not read(), as the engine moves the file's position.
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

    // engine/android/src/lib.rs implements these. It relies on the file staying open and on nobody
    // else using the bitmap until they return. The numbers from stops to lift are those of [Adjustments].

    /**
     * The size of the upright scan, with the width in the high half and the height in the low one.
     * Refuses whatever [developRegion] would refuse before its first row, including a photo too small for [grain].
     */
    private external fun measure(
        dng: Int,
        look: Int,
        stops: Float,
        kelvin: Int,
        glow: Float,
        lift: Float,
        grain: Boolean,
    ): Long

    /**
     * Fills [bitmap], which has the size of the region from [left] to [height]. [seed] places the
     * crystals, and only matters with [grain]. Calls back on this thread only.
     */
    private external fun developRegion(
        dng: Int,
        bitmap: Bitmap,
        look: Int,
        stops: Float,
        kelvin: Int,
        glow: Float,
        lift: Float,
        grain: Boolean,
        seed: Long,
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        threads: Int,
        checkActive: Runnable,
        progress: RenderProgress,
    )
}
