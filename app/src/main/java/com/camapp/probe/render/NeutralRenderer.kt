package com.camapp.probe.render

import android.graphics.Bitmap
import com.camapp.probe.raw.BayerDng
import java.io.File

private const val BAND_ROWS = 32

/** Develops a Camera2 DNG into a plain upright sRGB scan of its default crop. */
internal object NeutralRenderer {
    /** Calls [checkActive] before placing each band. It can throw to abandon the render. */
    fun render(file: File, checkActive: () -> Unit = {}): Bitmap = BayerDng.open(file).use { raw ->
        val upright = Upright(raw.orientation, raw.cropWidth, raw.cropHeight)
        val demosaic = BilinearDemosaic(raw.width, raw.height, raw.pattern, raw::readRow)
        val color = NeutralColor(raw.neutral, raw.forwardMatrix, raw.baselineExposure)
        val bitmap = Bitmap.createBitmap(upright.width, upright.height, Bitmap.Config.ARGB_8888)
        try {
            scan(demosaic, color, raw.left, raw.top, upright) { pixels, band ->
                checkActive()
                bitmap.setPixels(pixels, 0, band.width, band.left, band.top, band.width, band.height)
            }
        } catch (failure: Throwable) {
            bitmap.recycle()
            throw failure
        }
        bitmap
    }
}

/**
 * Develops the crop at [left], [top] in bands of a few rows, handing each to [place] already
 * upright. The pixel buffer is reused, so [place] must copy what it keeps. If [place] throws, no
 * further rows are developed.
 */
internal fun scan(
    demosaic: BilinearDemosaic,
    color: NeutralColor,
    left: Int,
    top: Int,
    upright: Upright,
    place: (IntArray, Band) -> Unit,
) {
    val width = upright.sourceWidth
    val height = upright.sourceHeight
    require(left >= 0 && top >= 0 && width <= demosaic.width - left && height <= demosaic.height - top) {
        "Crop ${width}x$height at $left,$top is outside ${demosaic.width}x${demosaic.height}"
    }
    val red = FloatArray(width)
    val green = FloatArray(width)
    val blue = FloatArray(width)
    val pixels = IntArray(width * minOf(BAND_ROWS, height))
    for (firstRow in 0 until height step BAND_ROWS) {
        val rows = minOf(BAND_ROWS, height - firstRow)
        val band = upright.band(firstRow, rows)
        for (row in 0 until rows) {
            demosaic.row(top + firstRow + row, left, red, green, blue)
            color.row(red, green, blue, pixels, band.origin + row * band.rowStep, band.columnStep)
        }
        place(pixels, band)
    }
}
