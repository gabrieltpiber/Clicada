package com.camapp.probe

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.MediaStore.Images.Media
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import com.camapp.probe.render.ChartDng
import com.camapp.probe.render.Look
import com.camapp.probe.render.NeutralRenderer
import com.camapp.probe.render.Tag
import com.camapp.probe.render.longs
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val TIMEOUT_MILLIS = 15_000L

/** Takes synthetic DNGs through a darkroom of their own. The app's real originals are out of reach. */
class DarkroomModelTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val saved = SavedStateHandle()
    private lateinit var originals: File
    private lateinit var source: File
    private lateinit var app: Application
    private lateinit var model: DarkroomModel
    private val darkrooms = mutableListOf<DarkroomModel>()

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
        model = darkroom()
    }

    /**
     * Stops what is still rendering, as the next test would have to wait for it. The folder removes
     * itself. Gallery is shared, but these names are unique to this test's files.
     */
    @After fun cleanUp() {
        onMain { darkrooms.forEach { it.viewModelScope.cancel() } }
        for (negative in Negatives(originals).list()) {
            for (look in Look.entries) for (grain in listOf(false, true)) {
                val name = jpegName(negative, Recipe.of(look, grain))
                app.contentResolver.delete(photos, "${Media.DISPLAY_NAME} = ?", arrayOf(name))
            }
        }
    }

    @Test fun importsDevelopsAndExports() {
        val dng = ChartDng.encode(orientation = 6)
        val negative = importNegative(dng)
        onMain { model.develop(negative) }
        val scan = awaitScan(Recipe(Look.Tungsten, grain = false))
        assertEquals(ChartDng.CROP_HEIGHT to ChartDng.CROP_WIDTH, scan.width to scan.height)
        assertEquals(scan.width to scan.height, scan.preview.width to scan.preview.height)

        onMain { model.saveJpeg(negative, scan) }
        assertSucceeded()
        val jpeg = publishedJpeg("${negative.file.nameWithoutExtension}_Tungsten.jpg")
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

        val restored = darkroom()
        assertEquals(negative, onMain { restored.frame?.negative })

        onMain { model.closeFrame() }
        val empty = darkroom()
        assertNull(onMain { empty.frame })
    }

    @Test fun developsEachLook() {
        val negative = openNegative()
        for (look in Look.entries) {
            onMain { model.choose(look) }
            val scan = awaitScan(Recipe(look))
            assertArrayEquals("$look", render(negative, look), scan.jpeg)
        }
    }

    @Test fun rapidSwitchingEndsOnTheLastLook() {
        val negative = openNegative()
        awaitScan(Recipe())
        onMain {
            model.choose(Look.Midnight)
            SystemClock.sleep(300) // Long enough to finish, with the result waiting for this thread.
            model.choose(Look.Neutral)
            model.choose(Look.Silver)
            // Until Silver is ready, what is on screen still says that it is Tungsten.
            assertEquals(Scan.Developing, model.frame?.scan)
            assertEquals(Recipe(Look.Silver), model.frame?.recipe)
            assertEquals(Recipe(Look.Tungsten), model.frame?.finished?.recipe)
        }
        val scan = await {
            assertNotEquals(Look.Midnight, model.frame?.finished?.recipe?.look)
            model.frame?.scan as? Scan.Ready
        }
        assertEquals(Recipe(Look.Silver), scan.recipe)
        assertArrayEquals(render(negative, Look.Silver), scan.jpeg)
    }

    @Test fun goingBackToTheFinishedLookDropsTheOneInProgress() {
        openNegative()
        val tungsten = awaitScan(Recipe())
        onMain {
            model.choose(Look.Midnight)
            SystemClock.sleep(300)
            model.choose(Look.Tungsten)
            assertSame(tungsten, model.frame?.scan)
        }
        instrumentation.waitForIdleSync()
        assertSame(tungsten, onMain { model.frame?.scan })
        onMain {
            model.choose(Look.Tungsten) // Already chosen, so nothing starts over.
            assertSame(tungsten, model.frame?.scan)
        }
    }

    @Test fun restoresTheRecipeOfTheOpenFrameOnly() {
        val negative = openNegative()
        onMain { model.choose(Look.Silver) }
        val smooth = darkroom()
        assertEquals(Recipe(Look.Silver), onMain { smooth.frame?.recipe })
        onMain { model.setGrain(true) }
        val grainy = darkroom()
        assertEquals(Recipe(Look.Silver, grain = true), onMain { grainy.frame?.recipe })

        onMain {
            model.closeFrame()
            model.develop(negative)
            assertEquals(Recipe(Look.Tungsten, grain = false), model.frame?.recipe)
        }
    }

    /** The app never saves this, but a crash here would come back each time the app is reopened. */
    @Test fun restoresANeutralFrameThatWasSavedWithGrain() {
        val negative = openNegative()
        onMain {
            model.choose(Look.Neutral)
            saved[OPEN_GRAIN] = true
        }
        model = darkroom()
        assertEquals(negative, onMain { model.frame?.negative })
        awaitScan(Recipe(Look.Neutral))
        assertEquals(false, onMain { saved.get<Boolean>(OPEN_GRAIN) })
    }

    @Test fun grainStaysOnBetweenFilmsButNotThroughNeutral() {
        openNegative()
        onMain {
            model.setGrain(true)
            model.choose(Look.Midnight)
            assertEquals(Recipe(Look.Midnight, grain = true), model.frame?.recipe)
            model.choose(Look.Neutral)
            model.setGrain(true)
            assertEquals(Recipe(Look.Neutral), model.frame?.recipe)
            model.choose(Look.Midnight)
            assertEquals(Recipe(Look.Midnight), model.frame?.recipe)
        }
    }

    /** The chart is far smaller than grain needs. */
    @Test fun recoversFromAPhotoTooSmallForGrain() {
        val negative = openNegative()
        val original = negative.file.readBytes()
        val smooth = awaitScan(Recipe())
        onMain { model.setGrain(true) }
        val failure = await { model.frame?.scan as? Scan.Failed }
        assertTrue(failure.reason, "1000 pixels" in failure.reason)
        assertArrayEquals(original, negative.file.readBytes())

        // Trying the same again is allowed, and refused again.
        onMain {
            model.develop(negative, model.frame!!.recipe)
            assertEquals(Scan.Developing, model.frame?.scan)
        }
        await { model.frame?.scan as? Scan.Failed }

        onMain {
            model.develop(negative, model.frame!!.recipe.simpler!!)
            assertSame(smooth, model.frame?.scan)
        }
    }

    @Test fun turningGrainOffWhileItDevelopsFreesTheDarkroom() {
        // Just wide enough for grain, and no taller than it has to be.
        val negative = importNegative(ChartDng.encode(orientation = 1, across = 13))
        onMain { model.develop(negative) }
        val smooth = awaitScan(Recipe())
        onMain {
            model.setGrain(true)
            // Long enough to start. If it even finishes, the result is still waiting for this thread.
            SystemClock.sleep(300)
            model.setGrain(false)
            assertSame(smooth, model.frame?.scan)
            model.choose(Look.Silver)
        }
        // Renders take turns, so this one only comes if the grain has stopped.
        awaitScan(Recipe(Look.Silver))
    }

    @Test fun fallsBackToNeutralWhenAPhotoCannotGoOnFilm() {
        File(originals, "no film.dng").writeBytes(ChartDng.encode(orientation = 1) { remove(Tag.COLOR_MATRIX_1) })
        val negative = model.negatives.find("no film.dng")!!
        onMain { model.develop(negative) }
        val failure = await { model.frame?.scan as? Scan.Failed }
        assertTrue(failure.reason, "ColorMatrix1" in failure.reason)

        val simpler = onMain { model.frame!!.recipe.simpler!! }
        assertEquals(Recipe(Look.Neutral), simpler)
        assertNull(simpler.simpler)
        onMain { model.develop(negative, simpler) }
        awaitScan(simpler)
    }

    @Test fun aJpegKeepsTheLookItWasSavedWith() {
        val negative = openNegative()
        val name = negative.file.nameWithoutExtension
        val tungsten = awaitScan(Recipe())
        onMain {
            model.saveJpeg(negative, tungsten)
            model.choose(Look.Silver)
        }
        val notice = await { model.status as? Notice }
        assertFalse(notice.text, notice.failed)
        assertTrue(notice.text, notice.text.startsWith("Tungsten"))

        val silver = awaitScan(Recipe(Look.Silver))
        onMain { model.saveJpeg(negative, silver) }
        await { (model.status as? Notice)?.takeIf { it.text.startsWith("Silver") } }
        assertArrayEquals(tungsten.jpeg, publishedJpeg("${name}_Tungsten.jpg"))
        assertArrayEquals(silver.jpeg, publishedJpeg("${name}_Silver.jpg"))
    }

    /** On a sliver of film, as long as a whole frame but only four pixels high to be quick. */
    @Test fun aGrainyJpegSaysThatItHasGrain() {
        val across = 51
        val negative = importNegative(
            ChartDng.encode(orientation = 1, across = across) {
                put(Tag.DEFAULT_CROP_SIZE, longs(ChartDng.CROP_WIDTH * across, 4))
            },
        )
        val recipe = Recipe(Look.Tungsten, grain = true)
        onMain { model.develop(negative, recipe) }
        val scan = awaitScan(recipe)
        assertArrayEquals(render(negative, Look.Tungsten, grain = true), scan.jpeg)

        onMain { model.saveJpeg(negative, scan) }
        val notice = await { model.status as? Notice }
        assertFalse(notice.text, notice.failed)
        assertTrue(notice.text, notice.text.startsWith("Tungsten with grain JPEG"))
        assertArrayEquals(scan.jpeg, publishedJpeg("${negative.file.nameWithoutExtension}_Tungsten_Grain.jpg"))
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

    // Results arrive on the main thread, so what follows a call in the same onMain block normally
    // happens before that call's result. It isn't certain: withContext doesn't suspend if its work is
    // already done by the time it would, and then the result is there when the call returns. An import
    // is too slow for that. Copying a small file isn't.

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
        val firstCopy = folder.newFile()
        val secondCopy = folder.newFile()
        // The first export waits until the test releases it, or fails if that takes too long.
        val released = CountDownLatch(1)
        model = darkroom {
            DarkroomModel(app, saved) { target ->
                if (target == Uri.fromFile(firstCopy)) {
                    check(released.await(2 * TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) { "Never released." }
                }
                app.contentResolver.openOutputStream(target, "wt")
            }
        }
        val first = importNegative(ChartDng.encode(orientation = 1))
        val second = importNegative(ChartDng.encode(orientation = 6))
        try {
            onMain {
                model.develop(first)
                model.exportOriginal(first, Uri.fromFile(firstCopy))
                model.closeFrame()
                assertNull(model.status)
                model.develop(second)
                assertFalse(model.busy)
            }
            // The other frame isn't held up, and hears only about its own export.
            onMain { model.exportOriginal(second, Uri.fromFile(secondCopy)) }
            val notice = await { model.status as? Notice }
            assertFalse(notice.text, notice.failed)
            assertArrayEquals(second.file.readBytes(), secondCopy.readBytes())

            // The first export finishes only now, long after its frame was closed.
            assertEquals(0L, firstCopy.length())
            released.countDown()
            await { (firstCopy.length() == first.size).takeIf { it } }
            assertSame(notice, onMain { model.status })
        } finally {
            released.countDown()
        }
        onMain { model.develop(first) }
        assertSucceeded()
        assertArrayEquals(first.file.readBytes(), firstCopy.readBytes())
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

    /** Opens a darkroom that is closed again after the test. */
    private fun darkroom(open: () -> DarkroomModel = { DarkroomModel(app, saved) }): DarkroomModel =
        onMain { open().also { darkrooms += it } }

    private fun openNegative(): Negatives.Negative {
        val negative = importNegative(ChartDng.encode(orientation = 1))
        onMain { model.develop(negative) }
        return negative
    }

    private fun awaitScan(recipe: Recipe): Scan.Ready {
        val scan = await { model.frame?.scan as? Scan.Ready }
        assertEquals(recipe, scan.recipe)
        assertEquals(recipe, onMain { model.frame?.recipe })
        return scan
    }

    /** The JPEG the darkroom should make of [negative]. The engine always draws the same pixels. */
    private fun render(negative: Negatives.Negative, look: Look, grain: Boolean = false): ByteArray {
        val jpeg = ByteArrayOutputStream()
        NeutralRenderer.render(negative.file, look, grain).compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpeg)
        return jpeg.toByteArray()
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

    private fun publishedJpeg(name: String): ByteArray {
        val columns = arrayOf(Media._ID, Media.RELATIVE_PATH, Media.IS_PENDING)
        return app.contentResolver.query(photos, columns, "${Media.DISPLAY_NAME} = ?", arrayOf(name), null)!!.use {
            assertEquals(1, it.count)
            it.moveToFirst()
            assertEquals("Pictures/CamApp/", it.getString(1))
            assertEquals(0, it.getInt(2))
            val photo = Uri.withAppendedPath(photos, it.getString(0))
            app.contentResolver.openInputStream(photo)!!.use { stream -> stream.readBytes() }
        }
    }

    private val photos get() = Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    private fun <T : Any> await(read: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS
        while (SystemClock.uptimeMillis() < deadline) {
            onMain(read)?.let { return it }
            SystemClock.sleep(20)
        }
        throw AssertionError("Timed out. Status: ${model.status?.text}, scan: ${model.frame?.scan}")
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
}
