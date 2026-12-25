package com.camapp.probe

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.Size
import androidx.compose.ui.graphics.asImageBitmap
import com.camapp.probe.render.NeutralRenderer
import com.camapp.probe.render.Region
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.roundToInt

private const val PREVIEW_EDGE = 2048f
internal const val JPEG_QUALITY = 95

/**
 * Renders [file] to the JPEG that Gallery would get. The full-size bitmap never leaves this function,
 * so nothing on screen can leak it or draw it after it is recycled. [checkActive] is called at each
 * band or step, and can throw to abandon the render.
 */
internal fun renderJpeg(file: File, recipe: Recipe, checkActive: () -> Unit): ByteArray {
    val bitmap = NeutralRenderer.render(file, recipe.look, recipe.grain, recipe.adjustments, checkActive = checkActive)
    val compressed = ByteArrayOutputStream()
    try {
        checkActive()
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, compressed)) { "JPEG encoding failed." }
    } finally {
        bitmap.recycle() // Before the JPEG is copied out, so memory never holds all three.
    }
    checkActive()
    return compressed.toByteArray()
}

/** Renders only a [region] of the scan that [renderJpeg] makes, before any compression. */
internal fun renderRegion(file: File, recipe: Recipe, region: Region, checkActive: () -> Unit): Bitmap =
    NeutralRenderer.renderRegion(file, recipe.look, recipe.grain, recipe.adjustments, region, checkActive = checkActive)

/** Previews the very [jpeg] that Gallery would get. */
internal fun decodeScan(recipe: Recipe, jpeg: ByteArray): Scan.Ready {
    var full = Size(0, 0)
    val preview = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(jpeg))) { decoder, info, _ ->
        full = info.size
        val shrink = minOf(1f, PREVIEW_EDGE / maxOf(full.width, full.height))
        decoder.setTargetSize(
            (full.width * shrink).roundToInt().coerceAtLeast(1),
            (full.height * shrink).roundToInt().coerceAtLeast(1),
        )
    }
    return Scan.Ready(recipe, preview.asImageBitmap(), full.width, full.height, jpeg)
}
