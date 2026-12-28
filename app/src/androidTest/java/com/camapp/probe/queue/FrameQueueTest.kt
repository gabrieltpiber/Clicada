package com.camapp.probe.queue

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val TIMEOUT_MILLIS = 30_000L
private const val WAITING_MILLIS = 300L
private const val BUSY_MILLIS = 5_000L
private const val MIB = 1L shl 20
private const val WARM = "1 warm"
private const val COOL = "1 cool"
private const val GRAINY = "1 warm, with grain"
private const val NOT_A_JPEG = "This is not a JPEG."

/** The queue never looks inside an original, so any bytes will do. Rendering is up to each test. */
class FrameQueueTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val runs = mutableListOf<Run>()

    @get:Rule val folder = TemporaryFolder()

    /** One run of the app on [originals]. Whatever the next run knows, it has read from there. */
    private inner class Run(val originals: File = folder.newFolder()) {
        var freeBytes = Long.MAX_VALUE

        /** See [scanFiles]. */
        @Volatile var onWritten: () -> Unit = {}
        val database = QueueDatabase.open(context, originals)
        val queue = FrameQueue(database, originals, WARM, scans = scanFiles(originals) { onWritten() }) { freeBytes }
        val scans = File(originals, "queue/scans")

        init {
            runs += this
        }

        fun original(name: String, modified: Long = 1_000_000) = File(originals, name).apply {
            writeText("The negative $name")
            setLastModified(modified)
        }

        /** The original that most tests give the frame with this [number], even after it is deleted. */
        fun negative(number: Long) = File(originals, "CAM_${number}_1.dng")

        suspend fun register(name: String) = checkNotNull(queue.ensureRegistered(original(name)))

        suspend fun strip() = queue.frames.first()

        suspend fun frame(number: Long) = strip().single { it.number == number }

        suspend fun develop(jpeg: ByteArray = photo()) = queue.developNext { jpeg }

        /** Hands the queue a scan that was made elsewhere. */
        suspend fun keep(
            number: Long,
            madeWith: String,
            recipe: String = WARM,
            jpeg: ByteArray = photo(),
            onlyIfCurrent: Boolean = false,
        ) = queue.keepScan(frame(number).original, recipe, jpeg, madeWith, onlyIfCurrent)

        /** From now on, notes what each change makes of a frame: its recipe, its stage and the recipe of its scan. */
        fun recordChanges(): () -> List<List<String?>> {
            val sql = database.openHelper.writableDatabase
            sql.execSQL("CREATE TABLE changes (recipe TEXT, stage TEXT, scan TEXT)")
            sql.execSQL(
                "CREATE TRIGGER recorded AFTER UPDATE ON frames " +
                    "BEGIN INSERT INTO changes VALUES (NEW.recipe, NEW.stage, NEW.scan_recipe); END",
            )
            return {
                sql.query("SELECT recipe, stage, scan FROM changes ORDER BY rowid").use { rows ->
                    buildList<List<String?>> { while (rows.moveToNext()) add(List(3) { rows.getString(it) }) }
                }
            }
        }

        suspend fun assertCannotDelete(number: Long) {
            val failure = runCatching { queue.delete(negative(number)) }.exceptionOrNull()
            assertTrue("$failure", failure is IOException)
        }

        /** What is on disk right now, which is all that is left if the app dies at this moment. */
        fun snapshot(): File = folder.newFolder().also { originals.copyRecursively(it, overwrite = true) }

        /** What is on disk if the app dies while it develops the next frame. */
        suspend fun snapshotWhileDeveloping(): File {
            lateinit var disk: File
            assertEquals(DevelopmentOutcome.Developed, queue.developNext {
                disk = snapshot()
                photo()
            })
            return disk
        }
    }

    @After fun closeDatabases() = runs.forEach { it.database.close() }

    @Test fun numbersTheOriginalsOfOlderVersionsInShootingOrder() = test {
        val app = Run()
        app.original("IMP_1_1.dng", modified = 3_000_000)
        app.original("CAM_3_1.dng", modified = 1_000_000)
        app.original("CAM_2_1.dng", modified = 2_000_000)
        app.original("CAM_4_1.part")

        val strip = app.strip()
        assertEquals(listOf(3L to "IMP_1_1.dng", 2L to "CAM_2_1.dng", 1L to "CAM_3_1.dng"),
            strip.map { it.number to it.original.name })
        assertTrue(strip.all { it.stage == Stage.Waiting && it.recipe == WARM && !it.originalMissing })
        assertEquals(3_000_000L to app.original("IMP_1_1.dng").length(), strip[0].modified to strip[0].size)
        // The camera may still be writing that one.
        assertTrue(File(app.originals, "CAM_4_1.part").exists())

        val order = mutableListOf<Long>()
        while (app.queue.developNext { order += it.number; photo() } == DevelopmentOutcome.Developed) Unit
        assertEquals(listOf(1L, 2L, 3L), order)
    }

    @Test fun neverUsesANumberTwice() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        val second = app.register("CAM_2_1.dng")
        app.queue.delete(second.original)
        assertEquals(3L, app.register("CAM_3_1.dng").number)
        app.queue.delete(app.negative(3))

        val next = Run(app.snapshot())
        assertEquals(4L, next.register("CAM_4_1.dng").number)
        assertEquals(listOf(4L, 1L), next.strip().map { it.number })
    }

    @Test fun picksUpAnOriginalThatWasNeverRegistered() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        val original = app.original("CAM_2_1.dng")

        val next = Run(app.snapshot())
        assertEquals(listOf(2L, 1L), next.strip().map { it.number })

        // The same can happen while a new photo is waiting to be registered.
        val found = File(next.originals, original.name)
        next.queue.develop(next.negative(2), COOL)
        repeat(2) { assertEquals(2L, next.queue.ensureRegistered(found)?.number) }
        assertEquals(listOf(COOL, WARM), next.strip().map { it.recipe })
    }

    @Test fun keepsAScanWithItsThumbnail() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        val jpeg = photo(width = 1200, height = 800)
        assertEquals(DevelopmentOutcome.Developed, app.develop(jpeg))
        assertEquals(DevelopmentOutcome.Idle, app.develop())

        for (run in listOf(app, Run(app.snapshot()))) {
            val frame = run.frame(1)
            assertEquals(Stage.Ready, frame.stage)
            val scan = frame.scan!!
            assertEquals(Triple(WARM, 1200, 800), Triple(scan.recipe, scan.width, scan.height))
            assertArrayEquals(jpeg, scan.jpeg.readBytes())
            val thumbnail = BitmapFactory.decodeFile(scan.thumbnail.path)
            assertEquals(512 to 341, thumbnail.width to thumbnail.height)
            assertEquals(DevelopmentOutcome.Idle, run.queue.developNext { throw AssertionError("Developed it again") })
        }
    }

    @Test fun aFailureHoldsUpNobodyElse() = test {
        val app = Run()
        val failures = listOf(
            IllegalArgumentException("This photo is too small.") to "too small",
            IOException("EIO") to "couldn't be read",
        )
        for (index in 1..failures.size + 1) app.register("CAM_${index}_1.dng")
        for ((failure, _) in failures) assertEquals(DevelopmentOutcome.Failed, app.queue.developNext { throw failure })
        assertEquals(DevelopmentOutcome.Developed, app.develop())

        failures.forEachIndexed { index, (_, reason) ->
            val frame = app.frame(index + 1L)
            assertEquals(Stage.Failed, frame.stage)
            assertTrue(frame.failure, reason in frame.failure.orEmpty())
            assertTrue(frame.original.exists())
        }
        assertEquals(Stage.Ready, app.frame(3).stage)
        assertEquals(DevelopmentOutcome.Idle, app.develop())
    }

    @Test fun aRenderThatRunsOutOfMemoryLetsTheOthersGoFirst() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.register("CAM_2_1.dng")
        assertEquals(DevelopmentOutcome.OutOfMemory, app.queue.developNext { throw OutOfMemoryError() })
        assertEquals(Stage.Waiting to null, app.frame(1).run { stage to failure })

        val order = mutableListOf<Long>()
        while (app.queue.developNext { order += it.number; photo() } == DevelopmentOutcome.Developed) Unit
        assertEquals(listOf(2L, 1L), order)
    }

    /** The render is over before it can be stopped, but nobody wants its scan any more. */
    @Test fun aRenderThatFinishesTooLateHasNotDevelopedItsFrame() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        val outcome = app.queue.developNext {
            withContext(NonCancellable) { app.queue.develop(app.negative(1), COOL) }
            photo()
        }
        assertEquals(DevelopmentOutcome.Stopped, outcome)
        assertEquals(Stage.Waiting to null, app.frame(1).run { stage to scan })
        assertEquals(emptyList<File>(), app.scans.listFiles().orEmpty().toList())
    }

    @Test fun aRetryGoesToTheEndOfTheQueueButNotOfTheStrip() = test {
        val app = Run()
        for (index in 1..3) app.register("CAM_${index}_1.dng")
        app.queue.developNext { throw IOException() }

        app.queue.develop(app.negative(1), WARM)
        assertEquals(listOf(3L, 2L, 1L), app.strip().map { it.number })
        assertNull(app.frame(1).failure)
        val order = mutableListOf<Long>()
        while (app.queue.developNext { order += it.number; photo() } == DevelopmentOutcome.Developed) Unit
        assertEquals(listOf(2L, 3L, 1L), order)
    }

    @Test fun leavesNothingBehindWhenAScanCannotBeStored() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.develop(NOT_A_JPEG.toByteArray())

        assertEquals(Stage.Failed, app.frame(1).stage)
        assertTrue(app.frame(1).failure.orEmpty().contains("stored"))
        assertEquals(emptyList<File>(), app.scans.listFiles().orEmpty().toList())
    }

    @Test fun blamesAFrameOnlyForASecondCrashInARow() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.register("CAM_2_1.dng")

        val second = Run(app.snapshotWhileDeveloping())
        assertEquals(Stage.Waiting, second.frame(1).stage)
        val third = Run(second.snapshotWhileDeveloping())
        assertEquals(Stage.Failed, third.frame(1).stage)
        assertNotNull(third.frame(1).failure)
        assertEquals(DevelopmentOutcome.Developed, third.queue.developNext { assertEquals(2L, it.number); photo() })

        // A retry starts counting from zero.
        third.queue.develop(third.negative(1), WARM)
        val fourth = Run(third.snapshotWhileDeveloping())
        assertEquals(Stage.Waiting, fourth.frame(1).stage)
        assertEquals(Stage.Ready, fourth.frame(2).stage)
    }

    @Test fun usesAScanThatWasFinishedJustBeforeACrash() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        val unfinished = app.snapshotWhileDeveloping()
        val scan = app.scans.listFiles()!!.single()

        val finished = Run(unfinished.copy())
        scan.copyRecursively(File(finished.scans, scan.name))
        assertEquals(Stage.Ready, finished.frame(1).stage)
        assertArrayEquals(app.frame(1).scan!!.jpeg.readBytes(), finished.frame(1).scan!!.jpeg.readBytes())
        assertEquals(DevelopmentOutcome.Idle, finished.develop())

        // Before the rename it doesn't count, however complete it looks.
        val partial = Run(unfinished.copy())
        scan.copyRecursively(File(partial.scans, "${scan.name}.part"))
        assertEquals(Stage.Waiting, partial.frame(1).stage)
        assertEquals(emptyList<File>(), partial.scans.listFiles().orEmpty().toList())
        assertEquals(DevelopmentOutcome.Developed, partial.develop())
    }

    @Test fun developsAgainWhenAScanIsDamaged() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.develop()
        val damages = listOf<(CachedScan) -> Unit>(
            { it.jpeg.writeBytes(it.jpeg.readBytes().run { copyOf(size / 2) }) },
            { it.jpeg.writeBytes(ByteArray(0)) },
            { assertTrue(it.thumbnail.delete()) },
        )
        for (damage in damages) {
            val snapshot = app.snapshot()
            val id = app.scans.listFiles()!!.single().name
            val files = ScanFiles(File(snapshot, "queue/scans"))
            damage(CachedScan(WARM, 0, 0, files.jpegFile(id), files.thumbnailFile(id)))

            val next = Run(snapshot)
            assertEquals(Stage.Waiting, next.frame(1).stage)
            assertNull(next.frame(1).scan)
            assertEquals(DevelopmentOutcome.Developed, next.develop())
            assertEquals(Stage.Ready, next.frame(1).stage)
        }
    }

    @Test fun aPauseStopsTheRenderAndOutlivesTheApp() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        assertFalse(app.queue.paused.first())
        assertEquals(DevelopmentOutcome.Stopped, app.queue.developNext {
            app.queue.setPaused(true)
            awaitCancellation()
        })
        assertEquals(Stage.Waiting, app.frame(1).stage)
        assertEquals(DevelopmentOutcome.Idle, app.develop())

        val next = Run(app.snapshot())
        assertTrue(next.queue.paused.first())
        assertEquals(DevelopmentOutcome.Idle, next.develop())
        next.queue.setPaused(false)
        assertEquals(DevelopmentOutcome.Developed, next.develop())
        assertEquals(Stage.Ready, next.frame(1).stage)
    }

    @Test fun stoppingTheCallerIsNotACrash() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.register("CAM_2_1.dng")
        repeat(3) {
            val started = CompletableDeferred<Long>()
            val worker = launch {
                app.queue.developNext { frame ->
                    started.complete(frame.number)
                    awaitCancellation()
                }
            }
            assertEquals("It keeps its place", 1L, started.await())
            assertEquals(Stage.Developing, app.frame(1).stage)
            worker.cancelAndJoin()
            assertEquals(Stage.Waiting, app.frame(1).stage)
        }
        assertEquals(Stage.Waiting, Run(app.snapshotWhileDeveloping()).frame(1).stage)
    }

    /** The engine reports a cancelled render as an error of its own. */
    @Test fun aRenderThatFailsBecauseItWasStoppedHasNotFailed() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        assertEquals(DevelopmentOutcome.Stopped, app.queue.developNext {
            app.queue.setPaused(true)
            try {
                awaitCancellation()
            } finally {
                throw IllegalArgumentException("Abandoned.")
            }
        })
        assertEquals(Stage.Waiting, app.frame(1).stage)
    }

    @Test fun keepsTheLastScanWhileAnotherRecipeDevelops() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.develop()
        val warm = app.frame(1).scan!!

        app.queue.develop(app.negative(1), COOL)
        assertEquals(COOL to Stage.Waiting, app.frame(1).run { recipe to stage })
        assertEquals(warm, app.frame(1).scan)
        app.queue.develop(app.negative(1), WARM)
        assertEquals(Stage.Ready, app.frame(1).stage)
        assertEquals(DevelopmentOutcome.Idle, app.develop())

        app.queue.develop(app.negative(1), COOL)
        app.develop()
        assertEquals(COOL, app.frame(1).scan!!.recipe)
        assertFalse(warm.jpeg.exists())
        assertEquals(1, app.scans.listFiles()!!.size)
    }

    @Test fun changingTheRecipeDropsTheRenderInProgress() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        assertEquals(DevelopmentOutcome.Stopped, app.queue.developNext {
            app.queue.develop(app.negative(1), WARM) // Already on its way.
            assertEquals(Stage.Developing, app.frame(1).stage)
            app.queue.develop(app.negative(1), COOL)
            awaitCancellation()
        })
        assertNull(app.frame(1).scan)
        assertEquals(DevelopmentOutcome.Developed, app.queue.developNext { assertEquals(COOL, it.recipe); photo() })
        assertEquals(COOL, app.frame(1).scan!!.recipe)
    }

    @Test fun deletesOnlyWhatItWasAskedTo() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.register("CAM_2_1.dng")
        app.develop()
        val kept = app.frame(2).original.readBytes()

        app.queue.delete(app.negative(1))
        for (run in listOf(app, Run(app.snapshot()))) {
            assertEquals(listOf(2L), run.strip().map { it.number })
            assertFalse(File(run.originals, "CAM_1_1.dng").exists())
            assertEquals(emptyList<File>(), run.scans.listFiles().orEmpty().toList())
            assertArrayEquals(kept, run.frame(2).original.readBytes())
        }

        // Also while it is being developed.
        assertEquals(DevelopmentOutcome.Stopped, app.queue.developNext {
            app.queue.delete(it.original)
            awaitCancellation()
        })
        assertEquals(emptyList<QueueFrame>(), app.strip())
        assertEquals(DevelopmentOutcome.Idle, app.develop())
    }

    @Test fun finishesADeletionOnTheNextLaunch() = test {
        val app = Run()
        val original = app.register("CAM_1_1.dng").original
        val bytes = original.readBytes()
        // A directory that isn't empty can't be deleted like a file, so this gets stuck halfway.
        assertTrue(original.delete())
        assertTrue(File(original, "in the way").mkdirs())
        app.assertCannotDelete(1)
        assertEquals(emptyList<QueueFrame>(), app.strip())

        val snapshot = app.snapshot()
        val leftover = File(snapshot, original.name)
        assertTrue(leftover.deleteRecursively())
        leftover.writeBytes(bytes)
        val next = Run(snapshot)
        assertEquals(emptyList<QueueFrame>(), next.strip())
        assertFalse(leftover.exists())
        assertEquals(emptyList<QueueFrame>(), Run(next.snapshot()).strip())
    }

    @Test fun retriesAFailedDeletionWithoutARestart() = test {
        val app = Run()
        val original = app.register("CAM_1_1.dng").original
        app.develop()
        assertTrue(original.delete())
        val obstacle = File(original, "in the way").apply { assertTrue(mkdirs()) }
        app.assertCannotDelete(1)
        app.assertCannotDelete(1)

        // It is in nobody else's way.
        app.register("CAM_2_1.dng")
        app.register("CAM_3_1.dng")
        app.queue.delete(app.negative(3))
        assertEquals(DevelopmentOutcome.Developed, app.develop())
        assertEquals(listOf(2L), app.strip().map { it.number })
        assertTrue(original.exists())

        assertTrue(obstacle.delete())
        assertEquals(listOf(2L), app.strip().map { it.number })
        assertFalse(original.exists())
        assertEquals(listOf(2L), app.database.queue().all().map { it.number })
        app.queue.delete(app.negative(1))
    }

    @Test fun aDeletionWaitsForReaders() = test {
        val app = Run()
        val readers = listOf<suspend (File, suspend (File) -> ByteArray) -> ByteArray?>(
            { original, read -> app.queue.withOriginal(original, read) },
            { original, read -> app.queue.withScan(original) { read(it.jpeg) } },
        )
        readers.forEachIndexed { index, reader ->
            val original = app.register("CAM_${index}_1.dng").original
            app.develop()
            val started = CompletableDeferred<File>()
            val finish = CompletableDeferred<Unit>()
            val export = async {
                reader(original) { file ->
                    started.complete(file)
                    finish.await()
                    file.readBytes()
                }
            }
            val file = started.await()
            val bytes = file.readBytes()

            // Giving up on the deletion leaves the frame as it was.
            assertNull(withTimeoutOrNull(WAITING_MILLIS) { app.queue.delete(original) })
            assertEquals(Stage.Ready, app.queue.find(original)?.stage)

            val deletion = launch { app.queue.delete(original) }
            assertNull(withTimeoutOrNull(WAITING_MILLIS) { deletion.join() })
            assertTrue(file.exists())
            finish.complete(Unit)
            assertArrayEquals(bytes, export.await())
            deletion.join()
            assertFalse(file.exists())
            assertEquals(emptyList<QueueFrame>(), app.strip())
            assertNull(reader(original) { throw AssertionError("Read a deleted frame") })
        }
    }

    @Test fun aReaderThatFailsOrIsStoppedHoldsUpNoDeletion() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        val failure = runCatching {
            app.queue.withOriginal<Unit>(app.negative(1)) { throw IOException("Full") }
        }.exceptionOrNull()
        assertEquals("Full", failure?.message)

        val started = CompletableDeferred<Unit>()
        val export = launch {
            app.queue.withOriginal<Unit>(app.negative(1)) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        export.cancelAndJoin()
        app.queue.delete(app.negative(1))
        assertEquals(emptyList<QueueFrame>(), app.strip())
    }

    @Test fun aReplacedScanStaysUntilItsLastReaderIsDone() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        val jpeg = photo(width = 300)
        app.develop(jpeg)
        val started = List(2) { CompletableDeferred<CachedScan>() }
        val finish = List(2) { CompletableDeferred<Unit>() }
        val exports = List(2) { index ->
            async {
                app.queue.withScan(app.negative(1)) { scan ->
                    started[index].complete(scan)
                    finish[index].await()
                    assertTrue(scan.thumbnail.exists())
                    scan.jpeg.readBytes()
                }
            }
        }
        val warm = started.map { it.await() }.first()

        app.queue.develop(app.negative(1), COOL)
        assertEquals(DevelopmentOutcome.Developed, app.develop())
        assertEquals(COOL, app.frame(1).scan!!.recipe)
        assertEquals(COOL, app.queue.withScan(app.negative(1)) { it.recipe })
        for (index in exports.indices) {
            assertTrue(warm.jpeg.exists())
            finish[index].complete(Unit)
            assertArrayEquals(jpeg, exports[index].await())
        }
        assertFalse(warm.jpeg.exists())
        assertTrue(app.frame(1).scan!!.jpeg.exists())
        assertEquals(1, app.scans.listFiles()!!.size)
    }

    /** What it leaves behind is removed all the same. */
    @Test fun aReaderThatIsDoneDoesNotWaitForABusyQueue() = test {
        val app = Run()
        val original = app.register("CAM_1_1.dng").original
        app.develop()
        val busy = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var releasedInTime = false
        lateinit var change: Deferred<Unit>
        val old = checkNotNull(app.queue.withScan(app.negative(1)) { scan ->
            assertEquals(Kept.Scan, app.keep(1, GRAINY))
            change = async {
                app.queue.redevelop(original) {
                    busy.complete(Unit)
                    // Gives up in the end, or a reader that waits for this would never let the test fail.
                    releasedInTime = runBlocking { withTimeoutOrNull(BUSY_MILLIS) { release.await() } } != null
                    null
                }
            }
            busy.await()
            assertTrue(scan.jpeg.exists())
            scan
        })
        assertFalse(old.jpeg.exists())
        release.complete(Unit)
        change.await()
        assertTrue("The reader waited", releasedInTime)
        assertEquals(1, app.scans.listFiles()!!.size)
    }

    @Test fun keepsAScanThatWasMadeWithAnotherRecipe() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.develop()
        val replaced = app.frame(1).scan!!
        val jpeg = photo(width = 300)
        assertEquals(Kept.Scan, app.keep(1, GRAINY, jpeg = jpeg))
        assertFalse(replaced.jpeg.exists())

        for (run in listOf(app, Run(app.snapshot()))) {
            val frame = run.frame(1)
            assertEquals(WARM to Stage.Ready, frame.run { recipe to stage })
            val scan = frame.scan!!
            assertEquals(Triple(GRAINY, 300, 80), Triple(scan.recipe, scan.width, scan.height))
            assertArrayEquals(jpeg, scan.jpeg.readBytes())
            assertTrue(scan.thumbnail.isFile)
            assertEquals(DevelopmentOutcome.Idle, run.develop())
            // Nor does it need to be stored twice.
            assertEquals(Kept.Scan, run.keep(1, GRAINY))
            assertEquals(scan, run.frame(1).scan)
            assertEquals(1, run.scans.listFiles()!!.size)
        }

        // Another recipe still takes a render.
        app.queue.develop(app.negative(1), COOL)
        assertEquals(DevelopmentOutcome.Developed, app.develop())
        assertEquals(COOL, app.frame(1).scan!!.recipe)
    }

    @Test fun askingForTheRecipeOfTheFrameReplacesAScanMadeWithAnother() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.keep(1, GRAINY)
        app.queue.develop(app.negative(1), WARM)

        // It stays until then, as it may be all that is left if the original gets lost.
        for (run in listOf(app, Run(app.snapshot()))) {
            assertEquals(WARM to Stage.Waiting, run.frame(1).run { recipe to stage })
            val grainy = run.frame(1).scan!!
            assertEquals(GRAINY, grainy.recipe)
            assertTrue(grainy.jpeg.isFile)

            assertEquals(DevelopmentOutcome.Developed, run.develop())
            assertEquals(WARM, run.frame(1).scan!!.recipe)
            assertFalse(grainy.jpeg.exists())
            assertEquals(1, run.scans.listFiles()!!.size)
        }
    }

    @Test fun aScanFromElsewhereSparesAFrameItsRender() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.queue.developNext { throw IOException() }
        assertEquals(Kept.Scan, app.keep(1, WARM))
        assertEquals(Stage.Ready to null, app.frame(1).run { stage to failure })

        app.register("CAM_2_1.dng")
        assertEquals(DevelopmentOutcome.Stopped, app.queue.developNext {
            assertEquals(Kept.Scan, app.keep(2, GRAINY))
            awaitCancellation()
        })
        assertEquals(Stage.Ready, app.frame(2).stage)
        assertEquals(DevelopmentOutcome.Idle, app.develop())
        assertEquals(2, app.scans.listFiles()!!.size)
    }

    @Test fun aScanThatIsReplacedByOneFromElsewhereStaysUntilItsReaderIsDone() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        val jpeg = photo(width = 300)
        app.develop(jpeg)
        val old = checkNotNull(app.queue.withScan(app.negative(1)) { scan ->
            assertEquals(Kept.Scan, app.keep(1, GRAINY))
            assertEquals(GRAINY, app.frame(1).scan!!.recipe)
            assertArrayEquals(jpeg, scan.jpeg.readBytes())
            assertTrue(scan.thumbnail.exists())
            scan
        })
        assertFalse(old.jpeg.exists())
        assertEquals(1, app.scans.listFiles()!!.size)
    }

    @Test fun aLookAndItsScanChangeInOneStep() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.develop()
        val changes = app.recordChanges()
        val grainyCool = "$COOL, with grain"
        val change = listOf(COOL, "Ready", grainyCool)
        assertEquals(Kept.Scan, app.keep(1, grainyCool, recipe = COOL))
        assertEquals(listOf(change), changes())
        assertEquals(COOL to Stage.Ready, app.frame(1).run { recipe to stage })
        assertEquals(DevelopmentOutcome.Idle, app.develop())

        // So does giving it up. The scan is still there until then.
        app.queue.redevelop(app.frame(1).original) { frame -> COOL.takeIf { frame.scan?.recipe == grainyCool } }
        assertEquals(listOf(change, listOf(COOL, "Waiting", grainyCool)), changes())
        assertEquals(DevelopmentOutcome.Developed, app.develop())
        app.queue.redevelop(app.frame(1).original) { frame -> null.also { assertEquals(COOL, frame.scan?.recipe) } }
        assertEquals(Stage.Ready, app.frame(1).stage)
        // A frame can also change before it has any scan.
        app.register("CAM_2_1.dng")
        app.queue.redevelop(app.frame(2).original) { frame -> COOL.also { assertNull(frame.scan) } }
        assertEquals(COOL to Stage.Waiting, app.frame(2).run { recipe to stage })
    }

    /** The worker is free to start on the frame while the files of its scan are being written. */
    @Test fun aRenderThatStartsWhileAScanIsBeingKeptIsStopped() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        val started = CompletableDeferred<String>()
        lateinit var worker: Deferred<DevelopmentOutcome>
        app.onWritten = {
            app.onWritten = {}
            worker = async {
                app.queue.developNext {
                    started.complete(it.recipe)
                    awaitCancellation()
                }
            }
            // It never gets to see the new look without its scan.
            assertEquals(WARM, runBlocking { started.await() })
        }
        assertEquals(Kept.Scan, app.keep(1, GRAINY, recipe = COOL))
        assertEquals(DevelopmentOutcome.Stopped, worker.await())
        assertEquals(Triple(COOL, Stage.Ready, GRAINY), app.frame(1).run { Triple(recipe, stage, scan?.recipe) })
        assertEquals(DevelopmentOutcome.Idle, app.develop())
        assertEquals(1, app.scans.listFiles()!!.size)
    }

    @Test fun aCrashWhileAScanIsBeingKeptChangesNothing() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        val jpeg = photo(width = 300)
        app.develop(jpeg)
        lateinit var disk: File
        app.onWritten = { disk = app.snapshot() }
        assertEquals(Kept.Scan, app.keep(1, GRAINY, recipe = COOL))
        assertEquals(2, File(disk, "queue/scans").listFiles()!!.size)

        val next = Run(disk)
        assertEquals(WARM to Stage.Ready, next.frame(1).run { recipe to stage })
        assertArrayEquals(jpeg, next.frame(1).scan!!.jpeg.readBytes())
        assertEquals(1, next.scans.listFiles()!!.size)
        assertEquals(DevelopmentOutcome.Idle, next.develop())
    }

    @Test fun keepsNoScanOfAFrameThatChangesInTheMeantime() = test {
        val app = Run()
        val original = app.register("CAM_1_1.dng").original
        app.develop()
        val warm = app.frame(1).scan
        app.onWritten = { runBlocking { app.queue.develop(app.negative(1), COOL) } }
        assertEquals(Kept.Nothing, app.keep(1, GRAINY))
        assertEquals(Triple(COOL, Stage.Waiting, warm), app.frame(1).run { Triple(recipe, stage, scan) })
        assertEquals(1, app.scans.listFiles()!!.size)

        app.onWritten = { runBlocking { app.queue.delete(app.negative(1)) } }
        assertEquals(Kept.Scan, app.keep(1, COOL, recipe = COOL))
        app.onWritten = { throw AssertionError("Wrote a scan of a deleted frame") }
        assertEquals(Kept.Scan, app.queue.keepScan(original, WARM, photo()))
        assertEquals(emptyList<File>(), app.scans.listFiles().orEmpty().toList())
    }

    /** The scan is there already, but not yet for this look. */
    @Test fun keepingTheSameScanWithAnotherRecipeStillChangesThat() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.keep(1, GRAINY)
        assertEquals(Kept.Scan, app.keep(1, GRAINY, recipe = COOL))
        assertEquals(Triple(COOL, Stage.Ready, GRAINY), app.frame(1).run { Triple(recipe, stage, scan?.recipe) })
        assertEquals(1, app.scans.listFiles()!!.size)
    }

    @Test fun leavesAnotherRecipeAloneIfItWasToldTo() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.develop()
        val warm = app.frame(1)
        assertEquals(Kept.Nothing, app.keep(1, COOL, recipe = COOL, onlyIfCurrent = true))
        assertEquals(warm, app.frame(1))
        assertEquals(Kept.Scan, app.keep(1, GRAINY, onlyIfCurrent = true))
        assertEquals(GRAINY, app.frame(1).scan!!.recipe)
    }

    @Test fun keepsTheLookOfAScanThatCannotBeStored() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.develop()
        val warm = app.frame(1)
        assertEquals(Kept.Look, app.keep(1, GRAINY, jpeg = NOT_A_JPEG.toByteArray()))
        assertEquals(warm, app.frame(1)) // It has that look already, and a scan to go with it.

        app.onWritten = { throw IOException("No space left") }
        assertEquals(Kept.Look, app.keep(1, COOL, recipe = COOL))
        app.onWritten = {}
        assertEquals(Triple(COOL, Stage.Waiting, warm.scan), app.frame(1).run { Triple(recipe, stage, scan) })
        assertTrue(warm.scan!!.jpeg.exists())
        assertEquals(1, app.scans.listFiles()!!.size)

        // Without the database, not even that is possible.
        val before = app.frame(1)
        val sql = app.database.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER broken BEFORE UPDATE ON frames BEGIN SELECT RAISE(ABORT, 'Broken'); END")
        assertNotNull(runCatching { app.keep(1, GRAINY) }.exceptionOrNull())
        sql.execSQL("DROP TRIGGER broken")
        assertEquals(before, app.frame(1))
        assertEquals(1, app.scans.listFiles()!!.size)
    }

    @Test fun developsTheRecipeOfTheFrameOnceAScanMadeWithAnotherIsDamaged() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.develop()
        app.keep(1, GRAINY)
        val snapshot = app.snapshot()

        app.queue.invalidateScan(app.negative(1), app.frame(1).scan!!)
        // Or it is found out by a restart.
        val id = File(snapshot, "queue/scans").listFiles()!!.single().name
        ScanFiles(File(snapshot, "queue/scans")).jpegFile(id).writeBytes(ByteArray(0))
        for (run in listOf(app, Run(snapshot))) {
            assertEquals(Stage.Waiting to null, run.frame(1).run { stage to scan })
            assertEquals(DevelopmentOutcome.Developed, run.queue.developNext { assertEquals(WARM, it.recipe); photo() })
            assertEquals(WARM, run.frame(1).scan!!.recipe)
        }
    }

    @Test fun keepsWhatIsLeftOfAMissingOriginal() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.develop()
        app.queue.develop(app.negative(1), COOL)
        app.register("CAM_2_1.dng")
        val snapshot = app.snapshot()
        for (name in listOf("CAM_1_1.dng", "CAM_2_1.dng")) assertTrue(File(snapshot, name).delete())

        val next = Run(snapshot)
        assertTrue(next.strip().all { it.originalMissing })
        assertEquals(WARM to Stage.Ready, next.frame(1).run { recipe to stage })
        assertTrue(next.frame(1).scan!!.jpeg.exists())
        assertEquals(Stage.Failed, next.frame(2).stage)

        next.queue.develop(next.negative(1), COOL)
        next.queue.develop(next.negative(2), COOL)
        assertEquals(DevelopmentOutcome.Idle, next.develop())
        assertEquals(WARM to Stage.Ready, next.frame(1).run { recipe to stage })
        assertEquals(Stage.Failed, next.frame(2).stage)
        assertNull(next.queue.withOriginal(next.negative(1)) { it })
        assertEquals(WARM, next.queue.withScan(next.negative(1)) { it.recipe })
        next.freeBytes = (64 + 256) * MIB
        assertTrue("They need no room", next.queue.hasRoom(0))
    }

    @Test fun goesOnWithAnOriginalThatIsBack() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.develop()
        app.queue.develop(app.negative(1), COOL)
        app.register("CAM_2_1.dng")
        val snapshot = app.snapshot()
        val names = listOf("CAM_1_1.dng", "CAM_2_1.dng")
        for (name in names) assertTrue(File(snapshot, name).delete())
        val without = Run(snapshot)
        assertEquals(setOf(Stage.Ready, Stage.Failed), without.strip().map { it.stage }.toSet())

        val restored = without.snapshot()
        for (name in names) File(app.originals, name).copyTo(File(restored, name))
        val next = Run(restored)
        assertTrue(next.strip().all { it.stage == Stage.Waiting && it.failure == null && !it.originalMissing })
        assertEquals(COOL, next.frame(1).recipe)
        assertEquals(WARM, next.frame(1).scan!!.recipe)
        assertEquals(WARM, next.frame(2).recipe)
        repeat(2) { assertEquals(DevelopmentOutcome.Developed, next.develop()) }
        assertEquals(COOL, next.frame(1).scan!!.recipe)
        assertTrue(next.strip().all { it.stage == Stage.Ready })

        // Registering it does the same without a restart.
        for (name in names) {
            val file = File(without.originals, name)
            File(app.originals, name).copyTo(file)
            val frame = checkNotNull(without.queue.ensureRegistered(file))
            assertEquals(Stage.Waiting to false, frame.stage to frame.originalMissing)
        }
    }

    @Test fun aStorageErrorLeavesNoFrameDeveloping() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        val sql = app.database.openHelper.writableDatabase
        sql.execSQL(
            "CREATE TRIGGER broken BEFORE UPDATE ON frames WHEN OLD.stage = 'Developing' " +
                "BEGIN SELECT RAISE(ABORT, 'Broken'); END",
        )
        // The second one fails before it can claim a frame, and must not forget the first.
        repeat(2) {
            assertNotNull(runCatching { app.develop() }.exceptionOrNull())
            assertEquals(Stage.Developing, app.database.queue().all().single().stage)
        }
        sql.execSQL("DROP TRIGGER broken")

        // The worker only looks for frames that wait, so the strip itself has to say so.
        assertEquals(Stage.Waiting, app.frame(1).stage)
        assertEquals(emptyList<File>(), app.scans.listFiles().orEmpty().toList())
        assertEquals(DevelopmentOutcome.Developed, app.develop())
        assertEquals(Stage.Ready, app.frame(1).stage)
    }

    @Test fun aFailedRecoveryDoesNotStopALaterRender() = test {
        val app = Run()
        app.original("CAM_1_1.dng")
        val sql = app.database.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER broken BEFORE INSERT ON frames BEGIN SELECT RAISE(ABORT, 'Broken'); END")
        assertNotNull(runCatching { app.develop() }.exceptionOrNull())
        sql.execSQL("DROP TRIGGER broken")

        assertEquals(DevelopmentOutcome.Developed, app.queue.developNext {
            app.register("CAM_2_1.dng")
            assertEquals(Stage.Developing, app.frame(1).stage)
            photo()
        })
        assertEquals(Stage.Ready, app.frame(1).stage)
    }

    @Test fun everyScreenGetsTheSameQueue() {
        val files = folder.newFolder()
        val app = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = files
        }
        val screen = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File = throw AssertionError("Used the context of a screen")
        }
        val queue = FrameQueue.of(screen, WARM)
        assertSame(queue, FrameQueue.of(app, WARM))
        assertThrows(IllegalArgumentException::class.java) { FrameQueue.of(app, COOL) }
        assertSame(queue, FrameQueue.of(screen, WARM))
    }

    @Test fun losingTheDatabaseLosesNoOriginal() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.register("CAM_2_1.dng")
        app.develop()
        val snapshot = app.snapshot()
        for (file in File(snapshot, "queue").listFiles()!!) if (file.isFile) assertTrue(file.delete())

        val next = Run(snapshot)
        assertEquals(setOf("CAM_1_1.dng", "CAM_2_1.dng"), next.strip().map { it.original.name }.toSet())
        assertTrue(next.strip().all { it.stage == Stage.Waiting && it.original.exists() })
        assertEquals(emptyList<File>(), next.scans.listFiles().orEmpty().toList())
    }

    @Test fun writesThroughToStorage() = test {
        val app = Run()
        app.strip()
        fun pragma(name: String) = app.database.openHelper.writableDatabase.query("PRAGMA $name").use {
            it.moveToFirst()
            it.getString(0)
        }
        assertEquals("2", pragma("synchronous")) // FULL
        assertNotEquals("wal", pragma("journal_mode").lowercase())
    }

    private fun File.copy(): File = folder.newFolder().also { copyRecursively(it, overwrite = true) }

    private fun test(body: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(TIMEOUT_MILLIS) { body() } }
}

/**
 * The scans of a queue for [originals]. [onWritten] is called on a background thread each time that the files of
 * one are complete, but the queue has yet to give it to its frame. It isn't locked then, so anything can come in
 * between. An IOException counts as a failure to write them.
 */
internal fun scanFiles(originals: File, onWritten: () -> Unit): ScanFiles {
    val root = File(originals, "queue/scans")
    return ScanFiles(root) {
        it.syncDirectory()
        if (it == root) onWritten()
    }
}

internal fun photo(width: Int = 120, height: Int = 80): ByteArray {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
    return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
}
