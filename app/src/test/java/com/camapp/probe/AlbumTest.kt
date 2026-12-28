package com.camapp.probe

import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

/** That a photo is never added twice, whatever Gallery does, and always if it isn't there. */
class AlbumTest {
    private class FakeAlbum : Album {
        val photos = sortedMapOf<Long, ByteArray>()

        /** Those from before the app was renamed. */
        val inOldFolder = mutableSetOf<Long>()

        /** What goes wrong when one is read. */
        val failures = mutableMapOf<Long, Exception>()

        /** Those that are deleted right after they were listed. */
        val vanishing = mutableSetOf<Long>()

        /** What goes wrong when Gallery is asked for all photos of a size, or whether it still lists one. */
        var sizeFailure: Exception? = null
        var oldFolderFailure: Exception? = null
        var listFailure: Exception? = null

        override fun ofSize(bytes: Int, folder: String): List<Long> {
            val old = folder == OLD_GALLERY_FOLDER
            (if (old) oldFolderFailure else sizeFailure)?.let { throw it }
            return photos.filter { (photo, jpeg) -> jpeg.size == bytes && photo in inOldFolder == old }.keys.toList()
        }

        override fun lists(photo: Long): Boolean {
            listFailure?.let { throw it }
            return photo in photos
        }

        override fun open(photo: Long): InputStream {
            if (vanishing.remove(photo)) photos.remove(photo)
            failures[photo]?.let { throw it }
            return photos[photo]?.inputStream() ?: throw FileNotFoundException("No item at $photo")
        }

        override fun add(name: String, jpeg: ByteArray) {
            // Like Gallery, not the id of a deleted photo, as that would still be in [inOldFolder].
            photos[((photos.keys + inOldFolder).maxOrNull() ?: 0L) + 1] = jpeg
        }
    }

    /** What a query can throw. The last one is what an SQLiteException is to a caller. */
    private val queryFailures = listOf(
        IOException("No answer"),
        SecurityException("Not now"),
        IllegalArgumentException("Volume not found"),
        IllegalStateException("Couldn't read row 0"),
        RuntimeException("disk I/O error"),
    )

    private val album = FakeAlbum()
    private val jpeg = ByteArray(200_000) { (it * 7).toByte() }

    /** As large, but not the same. Only the last byte tells. */
    private val other = jpeg.copyOf().also { it[it.lastIndex]++ }

    @Test fun addsEachPhotoOnce() {
        assertEquals(PublishResult.Published, save())
        assertEquals(PublishResult.AlreadyThere, save())
        assertEquals(PublishResult.Published, save(other))
        assertEquals(PublishResult.AlreadyThere, save(other))
        assertEquals(2, album.photos.size)
    }

    @Test fun bringsBackADeletedPhoto() {
        save()
        album.photos.clear()
        assertNull(album.folderOf(jpeg))
        assertEquals(PublishResult.Published, save())
    }

    @Test fun addsNothingWhileGalleryDoesNotAnswer() {
        save()
        for (failure in queryFailures) {
            album.sizeFailure = failure
            assertUnsure()
        }
        album.sizeFailure = null
        assertEquals(PublishResult.AlreadyThere, save())
    }

    @Test fun addsNothingWhileGalleryDoesNotSayWhetherAPhotoIsGone() {
        save()
        album.failures[1L] = SecurityException("Not now")
        for (failure in queryFailures) {
            album.listFailure = failure
            assertUnsure()
        }
        album.photos.clear()
        album.photos[1L] = other
        assertUnsure() // It could be the same one, for all that Gallery says.
        album.listFailure = null
        album.failures.clear()
        assertEquals(PublishResult.Published, save())
    }

    @Test fun beingStoppedIsNotAnAnswer() {
        save()
        val stopped = CancellationException("Closed")
        album.sizeFailure = stopped
        assertSame(stopped, assertThrows(CancellationException::class.java) { album.folderOf(jpeg) })
        album.sizeFailure = null
        album.failures[1L] = IOException("Busy")
        album.listFailure = stopped
        assertSame(stopped, assertThrows(CancellationException::class.java) { album.folderOf(jpeg) })
    }

    @Test fun addsNothingWhileAPhotoOfThatSizeCannotBeRead() {
        save()
        val failures = listOf(
            IOException("Busy"),
            SecurityException("Not now"),
            IllegalStateException("Provider died"),
            FileNotFoundException("Dead content provider"), // Android says so, but the photo is still there.
        )
        for (failure in failures) {
            album.failures[1L] = failure
            assertUnsure()
        }
        album.failures.clear()
        assertEquals(PublishResult.AlreadyThere, save())
    }

    @Test fun findsThePhotoDespiteAnotherThatCannotBeRead() {
        album.photos.putAll(mapOf(1L to other, 2L to jpeg, 3L to other))
        album.failures.putAll(mapOf(1L to IOException("Busy"), 3L to IOException("Busy")))
        assertEquals(PublishResult.AlreadyThere, save())
    }

    @Test fun aPhotoThatVanishesInTheMeantimeDoesNotCount() {
        save()
        album.vanishing += 1L
        assertEquals(PublishResult.Published, save())
        assertArrayEquals(jpeg, album.photos.values.single())
    }

    /** As after its file was deleted by an app that didn't tell Gallery. */
    @Test fun anEntryWithoutAFileDoesNotCount() {
        save()
        album.failures[1L] = FileNotFoundException("open failed: ENOENT (No such file or directory)")
        assertEquals(PublishResult.Published, save())
        assertEquals(2, album.photos.size)
    }

    @Test fun aPhotoInTheOldAlbumIsNotAddedAgain() {
        album.photos[1L] = jpeg
        album.inOldFolder += 1L
        repeat(2) { assertEquals(PublishResult.InOldAlbum, save()) }
        assertEquals(OLD_GALLERY_FOLDER, album.folderOf(jpeg))
        assertEquals(PublishResult.Published, save(other)) // As large, but not the same.
        assertEquals(GALLERY_FOLDER, album.folderOf(other))
        assertEquals(setOf(1L, 2L), album.photos.keys)
    }

    @Test fun aPhotoInBothAlbumsCountsAsInTheNewOne() {
        album.photos.putAll(mapOf(1L to jpeg, 2L to jpeg))
        album.inOldFolder += 1L
        assertEquals(PublishResult.AlreadyThere, save())
    }

    @Test fun aPhotoDeletedFromTheOldAlbumComesBackInTheNewOne() {
        album.photos.putAll(mapOf(1L to jpeg, 2L to other))
        album.inOldFolder += setOf(1L, 2L)
        album.vanishing += 1L
        assertEquals(PublishResult.Published, save())
        assertEquals(GALLERY_FOLDER, album.folderOf(jpeg))
        assertEquals(PublishResult.AlreadyThere, save())

        // The other one in the old album is left alone.
        assertEquals(setOf(2L, 3L), album.photos.keys)
        assertEquals(OLD_GALLERY_FOLDER, album.folderOf(other))
    }

    @Test fun addsNothingWhileTheOldAlbumDoesNotAnswer() {
        for (failure in queryFailures) {
            album.oldFolderFailure = failure
            assertUnsure()
        }
        album.oldFolderFailure = null
        assertEquals(PublishResult.Published, save())
    }

    @Test fun findsThePhotoInTheOldAlbumWhileTheNewOneDoesNotAnswer() {
        album.photos[1L] = jpeg
        album.inOldFolder += 1L
        album.sizeFailure = IOException("Busy")
        assertEquals(PublishResult.InOldAlbum, save())
    }

    private fun save(photo: ByteArray = jpeg) = album.publish("photo.jpg", photo)

    private fun assertUnsure() {
        val before = album.photos.size
        assertThrows(GalleryUnsure::class.java) { save() }
        assertThrows(GalleryUnsure::class.java) { album.folderOf(jpeg) }
        assertEquals(before, album.photos.size)
    }
}
