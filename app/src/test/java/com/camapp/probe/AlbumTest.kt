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

        /** What goes wrong when one is read. */
        val failures = mutableMapOf<Long, Exception>()

        /** Those that are deleted right after they were listed. */
        val vanishing = mutableSetOf<Long>()

        /** What goes wrong when Gallery is asked for all photos of a size, or whether it still lists one. */
        var sizeFailure: Exception? = null
        var listFailure: Exception? = null

        override fun ofSize(bytes: Int): List<Long> {
            sizeFailure?.let { throw it }
            return photos.filterValues { it.size == bytes }.keys.toList()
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
            photos[(photos.keys.maxOrNull() ?: 0L) + 1] = jpeg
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
        assertFalse(album.has(jpeg))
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
        assertSame(stopped, assertThrows(CancellationException::class.java) { album.has(jpeg) })
        album.sizeFailure = null
        album.failures[1L] = IOException("Busy")
        album.listFailure = stopped
        assertSame(stopped, assertThrows(CancellationException::class.java) { album.has(jpeg) })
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

    private fun save(photo: ByteArray = jpeg) = album.publish("photo.jpg", photo)

    private fun assertUnsure() {
        val before = album.photos.size
        assertThrows(GalleryUnsure::class.java) { save() }
        assertThrows(GalleryUnsure::class.java) { album.has(jpeg) }
        assertEquals(before, album.photos.size)
    }
}
