package com.camapp.probe

import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ExifInterface
import android.util.Size
import com.camapp.probe.queue.RecipeNotes
import com.camapp.probe.render.NeutralRenderer
import com.camapp.probe.render.NeutralRenderer.MAX_BYTES
import com.camapp.probe.render.NeutralRenderer.MIN_GRAIN_SIDE
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.DateFormat
import java.util.Date

internal const val LOW_STORAGE =
    "There isn't enough free storage to add and develop another photo. Free up some space and try again."

private const val HEADROOM = 16L shl 20
private const val CAPTURED = "CAM_"
private const val IMPORTED = "IMP_"

/**
 * The private originals. A DNG appears here whole or not at all, and is never changed afterwards.
 * An import only becomes one if [check] accepts it, which returns the long side of its scan. Until a new one is on
 * the roll, one of the [notes] says what to develop it with. An import without that note is refused, as it can be
 * repeated. A photo can't, so it is kept all the same.
 *
 * [roomToDevelop] tells whether there is space for another original of so many bytes and for what comes of it.
 */
internal class Negatives(
    private val directory: File,
    private val check: (File) -> Int = NeutralRenderer::check,
    private val notes: RecipeNotes = RecipeNotes(directory),
    private val roomToDevelop: (Long) -> Boolean = { directory.usableSpace > it + HEADROOM },
) {
    data class Negative(val file: File, val modified: Long, val size: Long) {
        val imported get() = file.name.startsWith(IMPORTED)
        val label: String get() = DateFormat.getDateTimeInstance().format(Date(modified))
    }

    /**
     * The original of a photo that was just taken. Unless its recipe was [noted], a crash before it is on the
     * roll loses that.
     */
    class Capture(val file: File, val noted: Boolean)

    /** The original of a photo that was just imported, and the recipe to develop it with. */
    class Import(val file: File, val recipe: Recipe)

    /** Ask before taking a photo. One that was taken is kept if it fits at all, see [capture]. */
    fun hasRoom(size: Size) = roomToDevelop(mosaicBytes(size.width, size.height))

    /** Newest first. Names can't order the list because captures and imports use different prefixes. */
    fun list(): List<Negative> = directory.listFiles { file -> file.extension == "dng" }
        .orEmpty().map(::describe)
        .sortedWith(compareByDescending<Negative> { it.modified }.thenByDescending { it.file.name })

    fun find(name: String): Negative? = File(directory, name).takeIf { it.isFile }?.let(::describe)

    fun save(
        profile: CameraProfile,
        result: TotalCaptureResult,
        image: Image,
        rotation: Int,
        recipe: Recipe,
    ): Capture {
        val orientation = when (rotation) {
            0 -> ExifInterface.ORIENTATION_NORMAL
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> error("Unexpected rotation")
        }
        return capture(mosaicBytes(image.width, image.height), recipe) { stream ->
            DngCreator(profile.info, result).use { writer ->
                writer.setOrientation(orientation)
                writer.writeImage(stream, image)
            }
        }
    }

    /** Keeps the photo that [write] writes, of about [bytes] bytes, to be developed with [recipe]. */
    fun capture(bytes: Long, recipe: Recipe, write: (OutputStream) -> Unit): Capture {
        var noted = true
        val file = commit(
            CAPTURED,
            hasRoom = { directory.usableSpace > bytes + HEADROOM },
            write,
            recipeFor = { recipe },
            unnoted = { noted = false },
        )
        return Capture(file, noted)
    }

    /**
     * Copies a DNG from outside the app, to be developed with [recipe]. One that is too small for grain goes without,
     * or it would only fail. Judges it only by its contents. Refusals are IllegalArgumentExceptions whose message
     * can be shown.
     */
    fun admit(source: InputStream, recipe: Recipe): Import {
        var fitting = recipe
        val file = commit(
            IMPORTED,
            hasRoom = { roomToDevelop(MAX_BYTES) },
            write = source::copyWithinLimit,
            recipeFor = {
                if (check(it) < MIN_GRAIN_SIDE) fitting = recipe.smooth
                fitting
            },
            unnoted = { throw IllegalArgumentException("clicada couldn't store its look. Check free storage and try again.", it) },
        )
        return Import(file, fitting)
    }

    /**
     * Each prefix must have a single writer: its .part files are taken for leftovers and deleted. [recipeFor] returns
     * what to develop the finished file with, or refuses it. If the note of that fails, [unnoted] decides: the original
     * is dropped if that throws, and kept otherwise.
     */
    private fun commit(
        prefix: String,
        hasRoom: () -> Boolean,
        write: (OutputStream) -> Unit,
        recipeFor: (File) -> Recipe,
        unnoted: (IOException) -> Unit,
    ): File {
        directory.listFiles { file -> file.name.startsWith(prefix) && file.extension == "part" }
            ?.forEach {
                notes.forget(it)
                it.delete()
            }
        require(hasRoom()) { LOW_STORAGE }
        val temporary = File.createTempFile("$prefix${System.currentTimeMillis()}_", ".part", directory)
        val target = File(directory, temporary.nameWithoutExtension + ".dng")
        try {
            FileOutputStream(temporary).use { stream ->
                write(stream)
                stream.fd.sync()
            }
            val recipe = recipeFor(temporary)
            check(temporary.length() > 0) { "Could not finish DNG." }
            try {
                notes.write(target, recipe.format()) // First, or a crash right after the rename would lose it.
            } catch (e: IOException) {
                unnoted(e)
            }
            check(temporary.renameTo(target)) { "Could not finish DNG." }
            return target
        } finally {
            temporary.delete()
            if (!target.exists()) notes.forget(target)
        }
    }

    private fun describe(file: File) = Negative(file, file.lastModified(), file.length())
}

private fun mosaicBytes(width: Int, height: Int) = 2L * width * height

/** Counts what arrives, since a provider's own idea of the size can be missing or wrong. */
private fun InputStream.copyWithinLimit(output: OutputStream) {
    val buffer = ByteArray(1 shl 16)
    var total = 0L
    while (true) {
        val count = read(buffer)
        if (count < 0) return
        total += count
        require(total <= MAX_BYTES) { "The file is larger than ${MAX_BYTES shr 20} MiB." }
        output.write(buffer, 0, count)
    }
}
