package com.camapp.probe

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.MediaStore.Images.Media
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException

internal const val GALLERY_FOLDER = "Clicada"

/** The album from when the app was called CamApp. Photos in it stay there and still count, but none are added. */
internal const val OLD_GALLERY_FOLDER = "CamApp"
private const val COMPARED_BYTES = 1 shl 16

/** Whether a photo was added to Gallery, or the very same file was in the album or the old one before. */
internal enum class PublishResult { Published, AlreadyThere, InOldAlbum }

/** Gallery may have the photo already, but doesn't say. So nothing was added. */
internal class GalleryUnsure(cause: Exception) : IOException("Gallery can't tell whether it has the photo.", cause)

/**
 * What saving takes of the album and the old one. Photos go by the ids that Gallery gives them. If Gallery
 * doesn't answer, this throws an IOException, or whatever its provider came up with. See [answer].
 */
internal interface Album {
    /** Every finished photo of [bytes] bytes in [folder]. */
    fun ofSize(bytes: Int, folder: String): List<Long>

    /** Whether [photo] is still listed in either album. */
    fun lists(photo: Long): Boolean

    fun open(photo: Long): InputStream

    /** Adds [jpeg] to [GALLERY_FOLDER], whole or not at all. */
    fun add(name: String, jpeg: ByteArray)
}

/** Adds a photo, unless one with exactly these bytes is there. Throws [GalleryUnsure] if that can't be told. */
internal fun Album.publish(name: String, jpeg: ByteArray): PublishResult =
    when (folderOf(jpeg)) {
        null -> {
            add(name, jpeg)
            PublishResult.Published
        }
        OLD_GALLERY_FOLDER -> PublishResult.InOldAlbum
        else -> PublishResult.AlreadyThere
    }

/**
 * The folder of a photo with exactly the bytes of [jpeg], or null if there is none. Those that were deleted in
 * the meantime don't count. If another one can't be read and none of the rest is the same, this throws
 * [GalleryUnsure].
 */
internal fun Album.folderOf(jpeg: ByteArray): String? {
    var doubt: Exception? = null
    for (folder in listOf(GALLERY_FOLDER, OLD_GALLERY_FOLDER)) {
        try {
            for (photo in answer { ofSize(jpeg.size, folder) }) {
                try {
                    if (answer { open(photo).use { it.matches(jpeg) } }) return folder
                } catch (e: IOException) {
                    if (!isGone(photo, e)) doubt = e
                }
            }
        } catch (e: IOException) {
            doubt = e
        }
    }
    doubt?.let { throw GalleryUnsure(it) }
    return null
}

/** Whether [photo] couldn't be read because it is gone. Its entry can outlast its file, which then says ENOENT. */
private fun Album.isGone(photo: Long, failure: IOException): Boolean = try {
    failure is FileNotFoundException && "ENOENT" in failure.message.orEmpty() || !answer { lists(photo) }
} catch (_: IOException) {
    false
}

/**
 * Returns what Gallery says to [question]. The errors of its provider arrive unchecked, such as an
 * SQLiteException, or a SecurityException for a photo that isn't of this app any more. All of them only mean
 * that there is no answer, so they become an IOException.
 */
private inline fun <T> answer(question: () -> T): T = try {
    question()
} catch (e: CancellationException) {
    throw e
} catch (e: RuntimeException) {
    throw IOException("Gallery didn't answer.", e)
}

/**
 * Held by whoever changes the albums. Two saves of a photo can't both miss the other's copy, and an entry
 * that is still being written isn't taken for a leftover.
 */
private val albumLock = Any()

private fun albumPath(folder: String) = "${Environment.DIRECTORY_PICTURES}/$folder"
private val photos get() = Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

/**
 * Adds a photo to Pictures/Clicada, unless one with exactly these bytes is there or in Pictures/CamApp. Names
 * don't count, as renders with different adjustments share theirs. It stays hidden from other apps until every
 * byte is written.
 */
internal fun ContentResolver.publishJpeg(name: String, jpeg: ByteArray): PublishResult =
    synchronized(albumLock) { ClicadaAlbum(this).publish(name, jpeg) }

/** Whether exactly these bytes are in either album, see [Album.folderOf]. Only reads photos of the same size. */
internal fun ContentResolver.hasJpeg(jpeg: ByteArray): Boolean =
    synchronized(albumLock) { ClicadaAlbum(this).folderOf(jpeg) != null }

private class ClicadaAlbum(private val resolver: ContentResolver) : Album {
    override fun ofSize(bytes: Int, folder: String) = finished("${Media.SIZE} = $bytes", folder)

    // Not by its own address, as that also finds what is in the trash.
    override fun lists(photo: Long) =
        finished("${Media._ID} = $photo", GALLERY_FOLDER, OLD_GALLERY_FOLDER).isNotEmpty()

    override fun open(photo: Long): InputStream =
        resolver.openInputStream(ContentUris.withAppendedId(photos, photo))
            ?: throw IOException("Gallery didn't open a photo.")

    override fun add(name: String, jpeg: ByteArray) = resolver.addToAlbum(name, jpeg)

    private fun finished(condition: String, vararg folders: String) =
        resolver.albumEntries(photos, folders.asList(), "${Media.IS_PENDING} = 0 AND $condition")
}

/**
 * Removes what a crash in the middle of a save left hidden in either album. [ownerPackage] is this app, as
 * entries of others are never touched. If Gallery refuses, it stays until the next try or until Android
 * expires it.
 */
@Suppress("DEPRECATION") // What replaces setIncludePending needs Android 11.
internal fun ContentResolver.cleanPendingJpegs(ownerPackage: String) = synchronized(albumLock) {
    val leftovers = runCatching {
        val own = "${Media.IS_PENDING} = 1 AND ${Media.OWNER_PACKAGE_NAME} = ?"
        val folders = listOf(GALLERY_FOLDER, OLD_GALLERY_FOLDER)
        albumEntries(MediaStore.setIncludePending(photos), folders, own, ownerPackage)
    }
    for (leftover in leftovers.getOrDefault(emptyList())) {
        runCatching { delete(ContentUris.withAppendedId(photos, leftover), null, null) }
    }
}

private fun ContentResolver.addToAlbum(name: String, jpeg: ByteArray) {
    val photo = checkNotNull(insert(
        photos,
        ContentValues().apply {
            put(Media.DISPLAY_NAME, name)
            put(Media.MIME_TYPE, "image/jpeg")
            put(Media.RELATIVE_PATH, albumPath(GALLERY_FOLDER))
            put(Media.IS_PENDING, 1)
        },
    )) { "Gallery didn't accept a new photo." }
    var published = false
    try {
        checkNotNull(openOutputStream(photo)) { "Gallery didn't open the new photo." }.use { it.write(jpeg) }
        published = update(photo, ContentValues().apply { put(Media.IS_PENDING, 0) }, null, null) == 1
        check(published) { "Gallery didn't publish the new photo." }
    } finally {
        // If this fails too, the entry stays hidden until cleanPendingJpegs.
        if (!published) runCatching { delete(photo, null, null) }
    }
}

/**
 * The photos in [folders] that meet [condition], with [values] for its placeholders. Without a storage
 * permission, Android only shows the app its own. Throws an IOException if there is no answer, which is
 * not the same as no photos.
 */
private fun ContentResolver.albumEntries(
    source: Uri,
    folders: List<String>,
    condition: String,
    vararg values: String,
): List<Long> {
    // Android ends the path with a slash, even if it was given without. This doesn't count on it.
    val paths = folders.map(::albumPath).flatMap { listOf("$it/", it) }
    val inFolders = "$condition AND ${Media.RELATIVE_PATH} IN (${paths.joinToString { "?" }})"
    val rows = query(source, arrayOf(Media._ID), inFolders, arrayOf(*values, *paths.toTypedArray()), null)
        ?: throw IOException("Gallery didn't answer.")
    return rows.use { buildList<Long> { while (rows.moveToNext()) add(rows.getLong(0)) } }
}

/** Compares piece by piece, as a second full-size JPEG would take a lot of memory. */
private fun InputStream.matches(bytes: ByteArray): Boolean {
    val piece = ByteArray(COMPARED_BYTES)
    var compared = 0
    while (true) {
        val count = read(piece)
        if (count < 0) return compared == bytes.size
        if (count > bytes.size - compared) return false
        if (ByteBuffer.wrap(piece, 0, count) != ByteBuffer.wrap(bytes, compared, count)) return false
        compared += count
    }
}
