package com.camapp.probe

import android.content.ContentUris
import android.content.ContentValues
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import android.provider.MediaStore.Images.Media
import com.camapp.probe.Negatives.Negative
import com.camapp.probe.queue.Stage
import com.camapp.probe.render.Adjustments
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

private const val ALREADY_THERE = "Already in the CamApp album in Gallery."

/** That Gallery gets each render once. Uses the real album, but only touches entries named after [stem]. */
internal class GallerySaveTest : QueuedDarkroom() {
    private class Entry(val uri: Uri, val pending: Boolean)

    /** Without an underscore, which would stand for any character in [entries]. */
    private val stem = "GallerySaveTest-${System.currentTimeMillis()}"
    private val photos = Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val resolver get() = app.contentResolver
    private lateinit var negative: Negative

    @Before fun takeAPhoto() {
        model = darkroom(develop = { _, recipe, _ -> render(recipe) })
        capture("$stem.dng")
        negative = awaitStage(1, Stage.Waiting).negative
    }

    @After fun emptyTheAlbum() {
        closeDarkrooms() // Or one could still be saving.
        entries().forEach { resolver.delete(it.uri, null, null) }
    }

    @Test fun savingTheSameRenderAgainAddsNothing() {
        val scan = openPhoto()
        assertFalse(scan.saved)
        repeat(6) { tap ->
            val notice = save(scan)
            assertFalse(notice.text, notice.failed)
            assertEquals(notice.text, tap > 0, notice.text == ALREADY_THERE)
            assertTrue(onMain { (model.frame?.scan as Scan.Ready).saved })
        }
        assertArrayEquals(scan.jpeg, read(entries().single()))

        // Once reopened, the darkroom no longer knows that it was saved, but Gallery does.
        onMain { model.closeFrame() }
        val reopened = openPhoto()
        assertFalse(reopened.saved)
        assertEquals(ALREADY_THERE, save(reopened).text)
        assertTrue(reopened.saved)
        assertEquals(1, entries().size)
    }

    @Test fun savingAgainBringsBackACopyThatWasDeletedInGallery() {
        val scan = openPhoto()
        save(scan)
        assertEquals(1, resolver.delete(entries().single().uri, null, null))
        assertEquals(0, entries().size)

        val notice = save(scan)
        assertTrue(notice.text, !notice.failed && notice.text.startsWith("Tungsten JPEG"))
        assertTrue(scan.saved)
        assertArrayEquals(scan.jpeg, read(entries().single()))
    }

    @Test fun anotherAdjustmentIsAnotherPhotoDespiteItsName() {
        openPhoto()
        val first = adjust(Adjustments(stops = 1f))
        save(first)
        assertTrue(first.saved)

        val second = adjust(Adjustments(stops = 2f))
        assertFalse(second.saved)
        assertEquals(jpegName(negative, first.recipe), jpegName(negative, second.recipe))
        assertEquals(first.jpeg.size, second.jpeg.size) // So only the bytes can tell them apart.
        val notice = save(second)
        assertTrue(notice.text, !notice.failed && notice.text != ALREADY_THERE)
        assertTrue(second.saved)
        assertEquals(setOf(first.jpeg.toList(), second.jpeg.toList()), entries().map { read(it).toList() }.toSet())

        // The first one was rendered anew, but Gallery still has it.
        val again = adjust(first.recipe.adjustments)
        assertFalse(again.saved)
        assertEquals(ALREADY_THERE, save(again).text)
        assertEquals(2, entries().size)
    }

    @Test fun aSaveThatFailsIsNoLongerSaved() {
        var full = false
        model = darkroom(
            develop = { _, recipe, _ -> render(recipe) },
            publish = { _, _ -> if (full) throw IOException("No space left") else PublishResult.Published },
        )
        val scan = openPhoto()
        save(scan)
        assertTrue(scan.saved)
        full = true
        val notice = save(scan)
        assertTrue(notice.text, notice.failed)
        assertFalse(scan.saved)
    }

    @Test fun startingRemovesWhatACrashLeftHiddenInTheAlbum() {
        val jpeg = render(Recipe())
        assertEquals(PublishResult.Published, resolver.publishJpeg("$stem.jpg", jpeg))
        val published = entries().single()
        val leftovers = setOf(
            leaveHidden("Pictures/CamApp", ByteArray(0)),
            leaveHidden("Pictures/CamApp", jpeg.copyOf(jpeg.size / 2)),
        )
        val elsewhere = leaveHidden("Pictures", jpeg)
        assertEquals(leftovers + elsewhere, hidden())
        resolver.cleanPendingJpegs("another.app")
        assertEquals(leftovers + elsewhere, hidden())

        model = darkroom(cleanPending = { resolver.cleanPendingJpegs(app.packageName) })
        await { (hidden() == setOf(elsewhere)).takeIf { it } }
        assertEquals(published.uri, entries().single { !it.pending }.uri)
        assertArrayEquals(jpeg, read(published))
    }

    /** Adds an entry as far as a crash during a save would have. */
    private fun leaveHidden(directory: String, written: ByteArray): Uri {
        val entry = resolver.insert(photos, ContentValues().apply {
            put(Media.DISPLAY_NAME, "$stem-${written.size}.jpg")
            put(Media.MIME_TYPE, "image/jpeg")
            put(Media.RELATIVE_PATH, directory)
            put(Media.IS_PENDING, 1)
        })!!
        resolver.openOutputStream(entry)!!.use { it.write(written) }
        return entry
    }

    private fun hidden(): Set<Uri> = entries().filter { it.pending }.map { it.uri }.toSet()

    private fun openPhoto(): Scan.Ready {
        onMain { model.develop(negative) }
        return awaitScan(Recipe())
    }

    private fun adjust(adjustments: Adjustments): Scan.Ready {
        onMain {
            model.adjust(adjustments)
            assertNotEquals(true, (model.frame?.scan as? Scan.Ready)?.saved) // From the first moment.
        }
        return awaitScan(Recipe(adjustments = adjustments))
    }

    private fun awaitScan(recipe: Recipe) =
        await { (model.frame?.scan as? Scan.Ready)?.takeIf { it.recipe == recipe } }

    private fun save(scan: Scan.Ready): Notice {
        onMain { model.saveJpeg(negative, scan) }
        return await { model.status as? Notice }
    }

    /**
     * A picture followed by its recipe, which decoders ignore. So no two recipes give the same file, and
     * recipes of the same length give files of the same size.
     */
    private fun render(recipe: Recipe): ByteArray {
        val jpeg = ByteArrayOutputStream()
        Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 95, jpeg)
        return jpeg.toByteArray() + "$stem\n${recipe.format()}".toByteArray()
    }

    @Suppress("DEPRECATION") // What replaces setIncludePending needs Android 11.
    private fun entries(): List<Entry> = resolver.query(
        MediaStore.setIncludePending(photos),
        arrayOf(Media._ID, Media.IS_PENDING),
        "${Media.DISPLAY_NAME} LIKE ?",
        arrayOf("$stem%"),
        null,
    )!!.use { rows ->
        buildList<Entry> {
            while (rows.moveToNext()) add(Entry(ContentUris.withAppendedId(photos, rows.getLong(0)), rows.getInt(1) == 1))
        }
    }

    private fun read(entry: Entry): ByteArray = resolver.openInputStream(entry.uri)!!.use { it.readBytes() }
}
