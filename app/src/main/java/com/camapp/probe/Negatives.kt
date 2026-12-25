package com.camapp.probe

import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ExifInterface
import android.util.Size
import com.camapp.probe.raw.BayerDng
import com.camapp.probe.render.NeutralColor
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.text.DateFormat
import java.util.Date

private const val HEADROOM = 16L shl 20
private const val CAPTURED = "CAM_"
private const val IMPORTED = "IMP_"

/** The private originals. A DNG appears here whole or not at all, and is never changed afterwards. */
internal class Negatives(private val directory: File) {
    data class Negative(val file: File, val modified: Long, val size: Long) {
        val imported get() = file.name.startsWith(IMPORTED)
        val label: String get() = DateFormat.getDateTimeInstance().format(Date(modified))
    }

    fun hasRoom(size: Size) = hasRoom(mosaicBytes(size.width, size.height))

    /** Newest first. Names can't order the list because captures and imports use different prefixes. */
    fun list(): List<Negative> = directory.listFiles { file -> file.extension == "dng" }
        .orEmpty().map(::describe)
        .sortedWith(compareByDescending<Negative> { it.modified }.thenByDescending { it.file.name })

    fun find(name: String): Negative? = File(directory, name).takeIf { it.isFile }?.let(::describe)

    fun save(profile: CameraProfile, result: TotalCaptureResult, image: Image, rotation: Int): File {
        val orientation = when (rotation) {
            0 -> ExifInterface.ORIENTATION_NORMAL
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> error("Unexpected rotation")
        }
        return commit(CAPTURED, mosaicBytes(image.width, image.height), write = { stream ->
            DngCreator(profile.info, result).use { writer ->
                writer.setOrientation(orientation)
                writer.writeImage(stream, image)
            }
        })
    }

    /**
     * Copies a DNG from outside the app, judging it only by its contents. Refusals are
     * IllegalArgumentExceptions whose message can be shown.
     */
    fun admit(source: InputStream): File =
        commit(IMPORTED, BayerDng.MAX_BYTES, write = source::copyWithinLimit, verify = ::requireDevelopable)

    /** Each prefix must have a single writer: its .part files are taken for leftovers and deleted. */
    private fun commit(
        prefix: String,
        bytes: Long,
        write: (FileOutputStream) -> Unit,
        verify: (File) -> Unit = {},
    ): File {
        directory.listFiles { file -> file.name.startsWith(prefix) && file.extension == "part" }
            ?.forEach { it.delete() }
        require(hasRoom(bytes)) { "There isn't enough free space on this phone." }
        val temporary = File.createTempFile("$prefix${System.currentTimeMillis()}_", ".part", directory)
        val target = File(directory, temporary.nameWithoutExtension + ".dng")
        try {
            FileOutputStream(temporary).use { stream ->
                write(stream)
                stream.fd.sync()
            }
            verify(temporary)
            check(temporary.length() > 0 && temporary.renameTo(target)) { "Could not finish DNG." }
            return target
        } finally {
            temporary.delete()
        }
    }

    private fun hasRoom(bytes: Long) = directory.usableSpace > bytes + HEADROOM

    private fun describe(file: File) = Negative(file, file.lastModified(), file.length())
}

private fun mosaicBytes(width: Int, height: Int) = 2L * width * height

/** Refuses whatever the darkroom would, down to colour that only fails once a render sets it up. */
private fun requireDevelopable(file: File) {
    BayerDng.open(file).use { raw -> NeutralColor(raw.neutral, raw.forwardMatrix, raw.baselineExposure) }
}

/** Counts what arrives, since a provider's own idea of the size can be missing or wrong. */
private fun InputStream.copyWithinLimit(output: OutputStream) {
    val buffer = ByteArray(1 shl 16)
    var total = 0L
    while (true) {
        val count = read(buffer)
        if (count < 0) return
        total += count
        require(total <= BayerDng.MAX_BYTES) { "The file is larger than ${BayerDng.MAX_BYTES shr 20} MiB." }
        output.write(buffer, 0, count)
    }
}
