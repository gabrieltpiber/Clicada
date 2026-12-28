package com.camapp.probe

import android.graphics.Bitmap
import android.util.Size
import androidx.compose.ui.graphics.asImageBitmap
import com.camapp.probe.image.decodeScaledJpeg
import com.camapp.probe.image.within
import com.camapp.probe.render.NeutralRenderer
import com.camapp.probe.render.Region
import java.io.File

/** Enough for every pixel of a photo of 12 megapixels, as a smaller preview would blur its grain. */
internal const val PREVIEW_EDGE = 4096f

/** What a preview makes do with if there isn't enough memory for more. */
internal const val FALLBACK_PREVIEW_EDGE = 2048f
internal const val JPEG_QUALITY = 95

/** What [renderJpeg] does. */
internal typealias RenderJpeg =
    (File, Recipe, checkActive: () -> Unit, threads: Int, onProgress: (done: Int, total: Int) -> Unit) -> ByteArray

/** What [renderScan] does. */
internal typealias RenderScan =
    (File, Recipe, checkActive: () -> Unit, threads: Int, onProgress: (done: Int, total: Int) -> Unit) -> Scan.Ready

/** What [renderRegion] does. */
internal typealias RenderPart =
    (File, Recipe, Region, checkActive: () -> Unit, threads: Int, onProgress: (done: Int, total: Int) -> Unit) -> Bitmap

/**
 * Renders [file] to the JPEG that Gallery would get. The full-size bitmap never leaves this file,
 * so nothing on screen can leak it or draw it after it is recycled. [checkActive] is called at each
 * band or step, and can throw to abandon the render. [threads] and [onProgress] are those of
 * [NeutralRenderer.render], so all bands are done a little before the JPEG is.
 */
internal fun renderJpeg(
    file: File,
    recipe: Recipe,
    checkActive: () -> Unit,
    threads: Int = NeutralRenderer.DEFAULT_THREADS,
    onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
): ByteArray {
    val full = renderWhole(file, recipe, checkActive, threads, onProgress)
    val jpeg = try {
        checkActive()
        encode(full)
    } finally {
        full.recycle()
    }
    checkActive()
    return jpeg
}

/** Renders [file] like [renderJpeg], and previews it without decoding that JPEG again. */
internal fun renderScan(
    file: File,
    recipe: Recipe,
    checkActive: () -> Unit,
    threads: Int = NeutralRenderer.DEFAULT_THREADS,
    onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
): Scan.Ready =
    finishScan(renderWhole(file, recipe, checkActive, threads, onProgress), recipe, checkActive = checkActive)

/**
 * What is left to do once [full] is rendered with [recipe]. Recycles [full] in any case, and what [makePreview]
 * returned if anything fails after that. That must be another bitmap than [full].
 */
internal fun finishScan(
    full: Bitmap,
    recipe: Recipe,
    makePreview: (Bitmap) -> Bitmap = { previewOf(it) },
    checkActive: () -> Unit = {},
): Scan.Ready {
    val size = Size(full.width, full.height)
    var made: Bitmap? = null
    try {
        checkActive()
        val jpeg = encode(full)
        checkActive()
        val preview = makePreview(full)
        made = preview
        checkActive()
        return Scan.Ready(recipe, preview.asImageBitmap(), size.width, size.height, jpeg)
    } catch (t: Throwable) { // Running out of memory too.
        made?.recycle()
        throw t
    } finally {
        full.recycle()
    }
}

/** Renders only a [region] of the scan that [renderJpeg] makes, before any compression. */
internal fun renderRegion(
    file: File,
    recipe: Recipe,
    region: Region,
    checkActive: () -> Unit,
    threads: Int = NeutralRenderer.DEFAULT_THREADS,
    onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
): Bitmap = with(recipe) {
    NeutralRenderer.renderRegion(
        file, look, grain, adjustments, region, threads,
        kit = kit, texture = texture, onProgress = onProgress, checkActive = checkActive,
    )
}

/** Previews a [jpeg] that was made with [recipe] before. */
internal fun decodeScan(recipe: Recipe, jpeg: ByteArray): Scan.Ready {
    val (full, preview) = asLargeAsFits { decodeScaledJpeg(jpeg, it) }
    return Scan.Ready(recipe, preview.asImageBitmap(), full.width, full.height, jpeg)
}

private fun renderWhole(
    file: File,
    recipe: Recipe,
    checkActive: () -> Unit,
    threads: Int,
    onProgress: (done: Int, total: Int) -> Unit,
): Bitmap = with(recipe) {
    NeutralRenderer.render(
        file, look, grain, adjustments, threads,
        kit = kit, texture = texture, onProgress = onProgress, checkActive = checkActive,
    )
}

private fun encode(full: Bitmap): ByteArray =
    NeutralRenderer.encodeJpeg(full, JPEG_QUALITY, NeutralRenderer.DEFAULT_THREADS)

/**
 * A copy of [full] that is only for drawing, like those of [decodeScan]. It stays when [full] is recycled.
 * [copy] is [Bitmap.copy], which returns null if it can't make one.
 */
internal fun previewOf(
    full: Bitmap,
    copy: (Bitmap, Bitmap.Config) -> Bitmap? = { bitmap, config -> bitmap.copy(config, false) },
): Bitmap = asLargeAsFits { edge ->
    val size = Size(full.width, full.height).within(edge)
    val scaled = Bitmap.createScaledBitmap(full, size.width, size.height, true)
    try {
        copy(scaled, Bitmap.Config.HARDWARE)
            ?: copy(scaled, Bitmap.Config.ARGB_8888)
            ?: throw OutOfMemoryError("The preview couldn't be made.")
    } finally {
        if (scaled !== full) scaled.recycle() // It can be the very same if there is nothing to scale.
    }
}

/** What [make] makes of a preview with this many pixels on the long side, or fewer if memory runs out. */
internal inline fun <T> asLargeAsFits(make: (edge: Float) -> T): T = try {
    make(PREVIEW_EDGE)
} catch (_: OutOfMemoryError) {
    make(FALLBACK_PREVIEW_EDGE)
}
