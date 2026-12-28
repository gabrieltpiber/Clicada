package com.camapp.probe

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Opens a document that is to be replaced, and empties it, or a longer one would leave its tail behind.
 *
 * Usually this returns a [DocumentOutput], and closing that verifies the write as far as the provider lets it. A
 * document that is only a part of a file has no descriptor for that. Then this falls back to a plain stream,
 * which is unverified: it only fails if a write itself does. Closing it without an error means that the
 * provider was handed every byte, but not that it kept them.
 */
internal fun ContentResolver.openToReplace(target: Uri): OutputStream? {
    val document = try {
        openFileDescriptor(target, "wt")
    } catch (_: FileNotFoundException) { // Also thrown for a document that is only a part of a file.
        null
    } catch (_: UnsupportedOperationException) {
        null
    }
    if (document != null) return DocumentOutput(document)
    return openOutputStream(target, "wt")?.also {
        Log.w("Clicada", "This provider can't confirm that it keeps what is written to it.")
    }
}

/**
 * Writes a [document] of another app, which may only get it through a pipe. A write that went into one says
 * nothing about where the bytes end up. So [close] gets them to storage if it can, and throws an IOException if
 * the other side has reported an error or died by then. What goes wrong there even later is out of reach.
 */
internal class DocumentOutput(private val document: ParcelFileDescriptor) : OutputStream() {
    private val output = FileOutputStream(document.fileDescriptor)
    private var closed = false

    override fun write(byte: Int) = output.write(byte)

    override fun write(bytes: ByteArray, offset: Int, length: Int) = output.write(bytes, offset, length)

    override fun close() {
        if (closed) return
        closed = true
        document.use { sync() }
        document.checkError() // Closing has picked up what the other side had to say.
    }

    private fun sync() {
        try {
            Os.fsync(document.fileDescriptor)
        } catch (e: ErrnoException) {
            if (e.errno !in UNSYNCABLE) throw IOException("Can't sync the document.", e)
        }
    }

    private companion object {
        /** What pipes and some file systems answer, as they have nothing to sync. */
        val UNSYNCABLE = setOf(OsConstants.EINVAL, OsConstants.EROFS, OsConstants.ESPIPE, OsConstants.ENOTSUP)
    }
}
