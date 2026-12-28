package com.camapp.probe

import android.content.ContentResolver
import android.content.ContentValues
import android.os.Environment
import android.provider.MediaStore
import android.provider.MediaStore.Images.Media

internal const val GALLERY_FOLDER = "Clicada"

/** Adds a photo to Pictures/Clicada. It stays hidden from other apps until every byte is written. */
internal fun ContentResolver.publishJpeg(name: String, jpeg: ByteArray) {
    val photo = checkNotNull(insert(
        Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        ContentValues().apply {
            put(Media.DISPLAY_NAME, name)
            put(Media.MIME_TYPE, "image/jpeg")
            put(Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$GALLERY_FOLDER")
            put(Media.IS_PENDING, 1)
        },
    )) { "Gallery didn't accept a new photo." }
    var published = false
    try {
        checkNotNull(openOutputStream(photo)) { "Gallery didn't open the new photo." }.use { it.write(jpeg) }
        published = update(photo, ContentValues().apply { put(Media.IS_PENDING, 0) }, null, null) == 1
        check(published) { "Gallery didn't publish the new photo." }
    } finally {
        // If this fails too, the entry stays hidden and Android expires it.
        if (!published) runCatching { delete(photo, null, null) }
    }
}
