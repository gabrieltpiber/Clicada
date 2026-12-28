package com.camapp.probe.render

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import java.io.File
import java.util.function.LongConsumer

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

    // What the engine takes, so that nobody has to ask it first. EngineContractTest compares these with the
    // engine's own.

    /** The most threads for a [render]. */
    const val MAX_THREADS = 8

    /** Of a whole file. */
    const val MAX_BYTES = 96L shl 20

    /** Of a mosaic, as its file has it. */
    const val MAX_SIDE = 8192
    const val MAX_PIXELS = 16_000_000

    /** The least pixels on the long side of a photo with grain. */
    const val MIN_GRAIN_SIDE = 1000

    private val seeds = CrystalSeeds()

    init {
        System.loadLibrary("clicada_engine_android")
    }

    /**
     * Refuses whatever a neutral [render] would, without developing a single row. Film can still
     * refuse the file, as it also depends on the camera's ColorMatrix.
     */
    fun check(file: File) {
        file.openToRead().use { it.measure(Look.Neutral, Adjustments(), kit = null, grain = false) }
    }

    /** Renders [Look.Neutral]. Calls [checkActive] before placing each band. It can throw to abandon the render. */
    fun render(file: File, checkActive: () -> Unit = {}): Bitmap =
        render(file, Look.Neutral, checkActive = checkActive)

    /**
     * Renders [look], with every crystal of the film if it is to have [grain]. That takes far longer
     * and needs a photo of at least [MIN_GRAIN_SIDE] pixels on the long side. The same file always gets the same
     * crystals, whatever the [adjustments]. [Look.Neutral] isn't film, so it never has any and ignores
     * the adjustments.
     *
     * Film develops on so many [threads], from 1 to [MAX_THREADS] and with this one among them. Their
     * number changes no pixel. [Look.Neutral] only ever takes this one. With [gpu], crystals develop on the
     * GPU if [grainsOnGpu] and no other render has it. That is much faster and changes no pixel either.
     *
     * Calls [checkActive] on this thread, at least once for each band and more often on film. After each
     * band it calls [onProgress] on this thread too, with how many are done and how many there are in
     * all. The last call has done equal to total. The first can take a while with [grain], as the file is
     * read for its seed before, unless [CrystalSeeds] still has that. Should the GPU fail, the bands start over
     * without it. Either can throw to abandon the render.
     *
     * With a [kit], the scan is only what that sees of the photo, drawn by its lens. Its grain is that of the kit's
     * film, whatever the look. That goes for [Look.Neutral] too, but for the grain.
     *
     * In the end it calls [onDeveloped] with whether the crystals came from the GPU. That is false if there are none.
     */
    fun render(
        file: File,
        look: Look,
        grain: Boolean = false,
        adjustments: Adjustments = Adjustments(),
        threads: Int = DEFAULT_THREADS,
        gpu: Boolean = true,
        kit: CameraKit? = null,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        onDeveloped: (onGpu: Boolean) -> Unit = {},
        checkActive: () -> Unit = {},
    ): Bitmap =
        develop(file, look, grain, adjustments, region = null, threads, gpu, kit, onProgress, onDeveloped, checkActive)

    /**
     * Renders no more than a [region] of the upright scan that [render] makes of the same file, with
     * the same pixels and the same crystals. The bitmap is as large as the region. Fails with an
     * IllegalArgumentException if the region leaves the scan.
     *
     * Takes [threads], [gpu] and [kit], and calls [onProgress], [onDeveloped] and [checkActive] like [render]. The
     * bands are those of the region.
     */
    fun renderRegion(
        file: File,
        look: Look,
        grain: Boolean = false,
        adjustments: Adjustments = Adjustments(),
        region: Region,
        threads: Int = DEFAULT_THREADS,
        gpu: Boolean = true,
        kit: CameraKit? = null,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        onDeveloped: (onGpu: Boolean) -> Unit = {},
        checkActive: () -> Unit = {},
    ): Bitmap =
        develop(file, look, grain, adjustments, region, threads, gpu, kit, onProgress, onDeveloped, checkActive)

    /** Develops the whole scan if there is no [region]. */
    private fun develop(
        file: File,
        look: Look,
        grain: Boolean,
        adjustments: Adjustments,
        region: Region?,
        threads: Int,
        gpu: Boolean,
        kit: CameraKit?,
        onProgress: (done: Int, total: Int) -> Unit,
        onDeveloped: (onGpu: Boolean) -> Unit,
        checkActive: () -> Unit,
    ): Bitmap {
        require(threads in 1..MAX_THREADS) { "A photo develops on 1 to $MAX_THREADS threads, not $threads." }
        return file.openToRead().use { dng ->
            val hasCrystals = grain && look.film
            // Refuses a photo too small for crystals before the whole file is read for their seed.
            val size = dng.measure(look, adjustments, kit, hasCrystals)
            val scan = Region(0, 0, width = size.high, height = size.low)
            val part = region ?: scan
            // Nor does a region outside the photo need a seed, or a bitmap that could be of any size.
            part.requireFits(scan.width, scan.height)
            val seed = if (hasCrystals) seeds.of(dng, checkActive) else 0L
            val bitmap = Bitmap.createBitmap(part.width, part.height, Bitmap.Config.ARGB_8888)
            try {
                val onGpu = with(adjustments) {
                    developRegion(
                        dng.fd, bitmap, look.id, stops, kelvin, glow, lift,
                        kit.bodyId, kit.opticId, kit.focal, hasCrystals, seed,
                        part.left, part.top, part.width, part.height, threads, gpu, checkActive,
                        progress = { onProgress(it.high, it.low) },
                    )
                }
                onDeveloped(onGpu)
            } catch (failure: Throwable) {
                bitmap.recycle()
                throw failure
            }
            bitmap
        }
    }

    private fun File.openToRead() = ParcelFileDescriptor.open(this, ParcelFileDescriptor.MODE_READ_ONLY)

    private fun ParcelFileDescriptor.measure(
        look: Look,
        adjustments: Adjustments,
        kit: CameraKit?,
        grain: Boolean,
    ): Long = with(adjustments) {
        measure(fd, look.id, stops, kelvin, glow, lift, kit.bodyId, kit.opticId, kit.focal, grain)
    }

    // The places of a body and a lens in `ALL` of engine/src/kit.rs, counted from 1. No kit is all zeros.
    private val CameraKit?.bodyId get() = if (this == null) 0 else body.ordinal + 1
    private val CameraKit?.opticId get() = if (this == null) 0 else optic.ordinal + 1
    private val CameraKit?.focal get() = this?.focalMm ?: 0

    /** The halves of a long in which the engine passes two numbers at once. */
    private val Long.high get() = (this ushr 32).toInt()
    private val Long.low get() = toInt()

    // engine/android/src/lib.rs implements these. It relies on the file staying open and on nobody
    // else using the bitmap until they return. The numbers from stops to lift are those of [Adjustments], and
    // those from body to focalMm come from a [CameraKit], or are 0 without one.

    /** The engine's own [MAX_THREADS]. */
    external fun maxThreads(): Int

    /**
     * Whether crystals can develop on the GPU. That takes one on which this was measured to be faster, and it
     * can't have failed since the app started. Slow the first time, so don't call it on the main thread.
     */
    external fun grainsOnGpu(): Boolean

    /**
     * The engine's own [Look.kelvin] for a [Look.id], or 0 if that isn't film. Fails with an
     * IllegalStateException if it knows no such look.
     */
    external fun balance(look: Int): Int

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
        body: Int,
        optic: Int,
        focalMm: Int,
        grain: Boolean,
    ): Long

    /**
     * Fills [bitmap], which has the size of the region from [left] to [height]. [seed] places the
     * crystals, and only matters with [grain]. Calls back on this thread only. [progress] gets how many
     * bands are done in the high half, and how many there are in the low one. Returns whether the crystals came
     * from the GPU.
     */
    private external fun developRegion(
        dng: Int,
        bitmap: Bitmap,
        look: Int,
        stops: Float,
        kelvin: Int,
        glow: Float,
        lift: Float,
        body: Int,
        optic: Int,
        focalMm: Int,
        grain: Boolean,
        seed: Long,
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        threads: Int,
        gpu: Boolean,
        checkActive: Runnable,
        progress: LongConsumer,
    ): Boolean
}
