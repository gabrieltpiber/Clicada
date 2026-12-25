package com.camapp.probe

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.MediaStore.Images.Media
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

internal const val GALLERY_FOLDER = "CamApp"
private const val COMPARED_BYTES = 1 shl 16

/** Whether a photo was added to Gallery, or the very same file was in the album before. */
internal enum class PublishResult { Published, AlreadyThere }

/**
 * Held by whoever changes the album. Two saves of a photo can't both miss the other's copy, and an entry
 * that is still being written isn't taken for a leftover.
 */
private val albumLock = Any()

private val albumPath get() = "${Environment.DIRECTORY_PICTURES}/$GALLERY_FOLDER"
private val photos get() = Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

/**
 * Adds a photo to Pictures/CamApp, unless one with exactly these bytes is there. Names don't count, as
 * renders with different adjustments share theirs. It stays hidden from other apps until every byte is
 * written.
 */
internal fun ContentResolver.publishJpeg(name: String, jpeg: ByteArray): PublishResult = synchronized(albumLock) {
    val sameSize = albumEntries(photos, "${Media.IS_PENDING} = 0 AND ${Media.SIZE} = ${jpeg.size}")
    if (sameSize.any { holds(it, jpeg) }) {
        PublishResult.AlreadyThere
    } else {
        addToAlbum(name, jpeg)
        PublishResult.Published
    }
}

/**
 * Removes what a crash in the middle of a save left hidden in the album. [ownerPackage] is this app, as
 * entries of others are never touched. If Gallery refuses, it stays until the next try or until Android
 * expires it.
 */
@Suppress("DEPRECATION") // What replaces setIncludePending needs Android 11.
internal fun ContentResolver.cleanPendingJpegs(ownerPackage: String) = synchronized(albumLock) {
    val leftovers = runCatching {
        val own = "${Media.IS_PENDING} = 1 AND ${Media.OWNER_PACKAGE_NAME} = ?"
        albumEntries(MediaStore.setIncludePending(photos), own, ownerPackage)
    }
    for (leftover in leftovers.getOrDefault(emptyList())) runCatching { delete(leftover, null, null) }
}

private fun ContentResolver.addToAlbum(name: String, jpeg: ByteArray) {
    val photo = checkNotNull(insert(
        photos,
        ContentValues().apply {
            put(Media.DISPLAY_NAME, name)
            put(Media.MIME_TYPE, "image/jpeg")
            put(Media.RELATIVE_PATH, albumPath)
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
 * The photos in the album that meet [condition], with [values] for its placeholders. Without a storage
 * permission, Android only shows the app its own.
 */
private fun ContentResolver.albumEntries(source: Uri, condition: String, vararg values: String): List<Uri> {
    // Android ends the path with a slash, even if it was given without. This doesn't count on it.
    val inAlbum = "$condition AND ${Media.RELATIVE_PATH} IN (?, ?)"
    val arguments = arrayOf(*values, "$albumPath/", albumPath)
    return query(source, arrayOf(Media._ID), inAlbum, arguments, null)?.use { rows ->
        buildList<Uri> { while (rows.moveToNext()) add(ContentUris.withAppendedId(photos, rows.getLong(0))) }
    }.orEmpty()
}

/** Whether [photo] has the bytes of [jpeg]. One that can't be read doesn't count. */
private fun ContentResolver.holds(photo: Uri, jpeg: ByteArray): Boolean = try {
    openInputStream(photo)?.use { it.matches(jpeg) } ?: false
} catch (_: IOException) {
    false
} catch (_: SecurityException) {
    false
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
