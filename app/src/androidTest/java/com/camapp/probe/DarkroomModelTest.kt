package com.camapp.probe

import android.app.Application
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.MediaStore.Images.Media
import androidx.lifecycle.SavedStateHandle
import androidx.test.platform.app.InstrumentationRegistry
import com.camapp.probe.render.ChartDng
import com.camapp.probe.render.Tag
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Takes synthetic DNGs through a darkroom of their own. The app's real originals are out of reach. */
class DarkroomModelTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val saved = SavedStateHandle()
    private lateinit var originals: File
    private lateinit var source: File
    private lateinit var app: Application
    private lateinit var model: DarkroomModel

    @get:Rule val folder = TemporaryFolder()

    /** The app, except that private originals live in [originals]. */
    private class IsolatedApp(base: Context, private val originals: File) : Application() {
        init {
            attachBaseContext(base)
        }

        override fun getNoBackupFilesDir() = originals
    }

    @Before fun openAnEmptyDarkroom() {
        originals = folder.newFolder()
        source = File(folder.root, "picked file without a useful name")
        app = IsolatedApp(instrumentation.targetContext.applicationContext, originals)
        model = onMain { DarkroomModel(app, saved) }
    }

    /** The folder removes itself. Gallery is shared, but these names are unique to this test's files. */
    @After fun removePublishedJpegs() {
        for (file in originals.listFiles().orEmpty()) {
            app.contentResolver.delete(photos, "${Media.DISPLAY_NAME} = ?", arrayOf(jpegName(file)))
        }
    }

    @Test fun importsDevelopsAndExports() {
        val dng = ChartDng.encode(orientation = 6)
        val negative = importNegative(dng)
        onMain { model.develop(negative) }
        val scan = await { model.frame?.scan as? Scan.Ready }
        assertEquals(ChartDng.CROP_HEIGHT to ChartDng.CROP_WIDTH, scan.width to scan.height)
        assertEquals(scan.width to scan.height, scan.preview.width to scan.preview.height)

        onMain { model.saveJpeg(negative, scan) }
        assertSucceeded()
        val jpeg = publishedJpeg(negative.file)
        assertArrayEquals(scan.jpeg, jpeg)
        val picture = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        assertEquals(scan.width to scan.height, picture.width to picture.height)

        // A longer file at the destination must not leave its tail behind the exported DNG.
        source.writeBytes(ByteArray(dng.size * 2))
        onMain { model.exportOriginal(negative, Uri.fromFile(source)) }
        assertSucceeded()
        assertArrayEquals(dng, source.readBytes())
        assertArrayEquals(dng, negative.file.readBytes())
    }

    @Test fun reopensTheFrameAfterProcessDeath() {
        val negative = importNegative(ChartDng.encode(orientation = 1))
        onMain { model.develop(negative) }

        val restored = onMain { DarkroomModel(app, saved) }
        assertEquals(negative, onMain { restored.frame?.negative })

        onMain { model.closeFrame() }
        assertNull(onMain { DarkroomModel(app, saved).frame })
    }

    @Test fun explainsWhyAFileWasRefused() {
        val refusals = mapOf(
            "isn't a DNG" to "This is not a negative. ".repeat(100).toByteArray(),
            "no ForwardMatrix1" to ChartDng.encode(orientation = 1) { remove(Tag.FORWARD_MATRIX_1) },
        )
        for ((reason, bytes) in refusals) {
            source.writeBytes(bytes)
            onMain { model.importDng(Uri.fromFile(source)) }

            val notice = await { model.status as? Notice }
            assertTrue(notice.failed)
            assertTrue(notice.text, reason in notice.text)
            assertEquals(emptyList<File>(), originals.listFiles().orEmpty().toList())
        }
    }

    // Results arrive on the main thread, so whatever follows a call in the same onMain block is
    // certain to happen before that call's result.

    @Test fun anImportReportsOnTheRollAndNotUnderAnOpenFrame() {
        val negative = importNegative(ChartDng.encode(orientation = 1))
        onMain {
            model.importDng(Uri.fromFile(source))
            assertTrue(model.busy)
            model.develop(negative)
            assertNull(model.status)
        }
        await { model.roll?.takeIf { it.size == 2 } }
        assertNull(onMain { model.status })

        onMain { model.closeFrame() }
        assertSucceeded()

        // Once seen, it doesn't come back.
        onMain {
            model.develop(negative)
            model.closeFrame()
            assertNull(model.status)
        }
    }

    @Test fun anExportReportsOnlyUnderItsOwnFrame() {
        val first = importNegative(ChartDng.encode(orientation = 1))
        val second = importNegative(ChartDng.encode(orientation = 6))
        onMain {
            model.develop(first)
            model.exportOriginal(first, Uri.fromFile(source))
            model.closeFrame()
            assertNull(model.status)
            model.develop(second)
            assertFalse(model.busy)
        }
        // The other frame isn't held up, and hears only about its own export.
        val copy = folder.newFile()
        onMain { model.exportOriginal(second, Uri.fromFile(copy)) }
        val notice = await { model.status as? Notice }
        assertFalse(notice.text, notice.failed)
        assertArrayEquals(second.file.readBytes(), copy.readBytes())

        onMain { model.develop(first) }
        assertSucceeded()
        assertArrayEquals(first.file.readBytes(), source.readBytes())
        onMain {
            model.develop(second)
            assertNull(model.status)
        }
    }

    @Test fun leavingTheDarkroomDismissesANoticeButNotARunningImport() {
        importNegative(ChartDng.encode(orientation = 1))
        onMain {
            assertTrue(model.status is Notice)
            model.dismissNotice()
            assertNull(model.status)

            model.importDng(Uri.fromFile(source))
            model.dismissNotice()
            assertTrue(model.busy)
        }
        assertSucceeded()
    }

    @Test fun aRenderThatFailsAfterItsFrameClosedDoesNotReopenIt() {
        val broken = File(originals, "broken.dng").apply { writeText("This is not a negative.") }
        onMain {
            model.develop(model.negatives.find(broken.name)!!)
            SystemClock.sleep(300) // Long enough to fail, with the result waiting for this thread.
            model.closeFrame()
        }
        instrumentation.waitForIdleSync()
        assertNull(onMain { model.frame })
    }

    private fun importNegative(dng: ByteArray): Negatives.Negative {
        val before = model.negatives.list()
        source.writeBytes(dng)
        onMain { model.importDng(Uri.fromFile(source)) }
        assertSucceeded()
        return (model.negatives.list() - before).single()
    }

    private fun assertSucceeded() {
        val notice = await { model.status as? Notice }
        assertFalse(notice.text, notice.failed)
    }

    private fun publishedJpeg(negative: File): ByteArray {
        val columns = arrayOf(Media._ID, Media.RELATIVE_PATH, Media.IS_PENDING)
        return app.contentResolver.query(photos, columns, "${Media.DISPLAY_NAME} = ?", arrayOf(jpegName(negative)), null)!!.use {
            assertEquals(1, it.count)
            it.moveToFirst()
            assertEquals("Pictures/CamApp/", it.getString(1))
            assertEquals(0, it.getInt(2))
            val photo = Uri.withAppendedPath(photos, it.getString(0))
            app.contentResolver.openInputStream(photo)!!.use { stream -> stream.readBytes() }
        }
    }

    private fun jpegName(negative: File) = "${negative.nameWithoutExtension}.jpg"

    private val photos get() = Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    private fun <T : Any> await(read: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            onMain(read)?.let { return it }
            SystemClock.sleep(20)
        }
        throw AssertionError("Timed out. Status: ${model.status?.text}")
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
}
