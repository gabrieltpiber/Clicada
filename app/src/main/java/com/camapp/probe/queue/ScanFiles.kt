package com.camapp.probe.queue

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Size
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.math.roundToInt

private const val THUMBNAIL_EDGE = 512f
private const val THUMBNAIL_QUALITY = 85
private const val END_OF_JPEG = 0xFFD9

/**
 * Finished scans, each with a thumbnail in a directory of its own under [root]. A scan is there whole
 * or not at all, and is never changed afterwards. All of them can be developed again.
 *
 * [syncDirectory] makes what was renamed in a directory last. For [root], it is the final step of [write].
 */
internal class ScanFiles(
    private val root: File,
    private val syncDirectory: (File) -> Unit = File::syncDirectory,
) {
    fun jpegFile(id: String) = File(File(root, id), "scan.jpg")

    fun thumbnailFile(id: String) = File(File(root, id), "thumbnail.jpg")

    /** Adds a scan and returns its size. Once this returns, not even a power cut undoes it. */
    fun write(id: String, jpeg: ByteArray): Size {
        val unfinished = File(root, "$id.part")
        val (size, thumbnail) = shrink(jpeg)
        try {
            if (!unfinished.mkdirs()) throw IOException("Can't create ${unfinished.name}.")
            File(unfinished, jpegFile(id).name).writeDurably { it.write(jpeg) }
            File(unfinished, thumbnailFile(id).name).writeDurably {
                // It returns false instead of passing on what went wrong with the stream.
                val written = thumbnail.compress(Bitmap.CompressFormat.JPEG, THUMBNAIL_QUALITY, it)
                if (!written) throw IOException("Can't write the thumbnail.")
            }
            syncDirectory(unfinished)
            if (!unfinished.renameTo(File(root, id))) throw IOException("Can't finish ${unfinished.name}.")
            syncDirectory(root)
            return size
        } finally {
            thumbnail.recycle()
            unfinished.deleteRecursively()
        }
    }

    /** The size of a scan, or null unless both of its pictures are there and complete. */
    fun measure(id: String): Size? = if (thumbnailFile(id).jpegSize() == null) null else jpegFile(id).jpegSize()

    fun remove(id: String) {
        File(root, id).deleteRecursively()
    }

    /** Removes all but the scans in [keep] and those [arriving] right now, including what a crash left unfinished. */
    fun sweep(keep: Set<String>, arriving: Set<String> = emptySet()) {
        root.listFiles().orEmpty()
            .filter { it.name !in keep && it.name.removeSuffix(".part") !in arriving }
            .forEach { it.deleteRecursively() }
    }
}

/** The size of [jpeg] and a small copy. It is scaled while decoding, so it never takes a full-size bitmap. */
private fun shrink(jpeg: ByteArray): Pair<Size, Bitmap> {
    var size = Size(0, 0)
    val small = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(jpeg))) { decoder, info, _ ->
        size = info.size
        val scale = minOf(1f, THUMBNAIL_EDGE / maxOf(size.width, size.height))
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE // It is compressed, not drawn.
        decoder.setTargetSize(
            (size.width * scale).roundToInt().coerceAtLeast(1),
            (size.height * scale).roundToInt().coerceAtLeast(1),
        )
    }
    return size to small
}

/** Null if this isn't a whole JPEG. Reads only its header and its end. */
private fun File.jpegSize(): Size? = try {
    val complete = RandomAccessFile(this, "r").use {
        it.seek(it.length() - 2)
        it.readUnsignedShort() == END_OF_JPEG
    }
    val header = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, header)
    if (complete && header.outWidth > 0) Size(header.outWidth, header.outHeight) else null
} catch (_: IOException) {
    null
}

private fun File.writeDurably(write: (OutputStream) -> Unit) = FileOutputStream(this).use {
    write(it)
    it.fd.sync()
}

/** Makes what was renamed or deleted in this directory stay that way after a power cut. */
internal fun File.syncDirectory() {
    try {
        val descriptor = Os.open(path, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(descriptor)
        } finally {
            Os.close(descriptor)
        }
    } catch (e: ErrnoException) { // Isn't an IOException, which is what callers expect of storage.
        throw IOException("Can't sync $name.", e)
    }
}
