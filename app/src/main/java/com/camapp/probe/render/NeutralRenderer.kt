package com.camapp.probe.render

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import java.io.File

/**
 * Develops a Camera2 DNG into a plain upright sRGB scan of its default crop. The work is done by the
 * Rust engine in engine/.
 *
 * A file that is damaged or needs something that isn't supported fails with an
 * IllegalArgumentException whose message can be shown, and one that can't be read with an IOException.
 */
internal object NeutralRenderer {
    init {
        System.loadLibrary("camapp_engine_android")
    }

    /** Refuses whatever [render] would, without developing a single row. */
    fun check(file: File) {
        file.openToRead().use { measure(it.fd) }
    }

    /** Calls [checkActive] before placing each band. It can throw to abandon the render. */
    fun render(file: File, checkActive: () -> Unit = {}): Bitmap = file.openToRead().use { dng ->
        val size = measure(dng.fd)
        val bitmap = Bitmap.createBitmap((size ushr 32).toInt(), size.toInt(), Bitmap.Config.ARGB_8888)
        try {
            develop(dng.fd, bitmap, checkActive)
        } catch (failure: Throwable) {
            bitmap.recycle()
            throw failure
        }
        bitmap
    }

    private fun File.openToRead() = ParcelFileDescriptor.open(this, ParcelFileDescriptor.MODE_READ_ONLY)

    // engine/android/src/lib.rs implements these. It relies on the file staying open and on nobody
    // else using the bitmap until they return.

    /** The size of the upright scan, with the width in the high half and the height in the low one. */
    private external fun measure(dng: Int): Long

    private external fun develop(dng: Int, bitmap: Bitmap, checkActive: Runnable)
}
