package com.camapp.probe.queue

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val WARM = "1 warm"
private const val COOL = "1 cool"

/** How an original gets its frame and keeps it, and how a frame gets rid of a damaged scan. */
class FrameRegistrationTest {
    private lateinit var originals: File
    private lateinit var database: QueueDatabase
    private lateinit var queue: FrameQueue

    /** What an older version has left behind, by the name of the original. */
    private val old = object : OldRecipes {
        val recipes = mutableMapOf<String, String>()
        override fun find(original: File) = recipes[original.name]
        override fun clear() = recipes.clear()
    }

    @get:Rule val folder = TemporaryFolder()

    @Before fun openAnEmptyQueue() {
        originals = folder.newFolder()
        database = QueueDatabase.open(InstrumentationRegistry.getInstrumentation().targetContext, folder.newFolder())
        restart()
    }

    @After fun closeDatabase() = database.close()

    @Test fun registeringAgainChangesNothing() = test {
        val original = original("CAM_1_1.dng")
        assertEquals(WARM, queue.ensureRegistered(original)?.recipe)
        queue.develop(original, COOL)
        queue.developNext { photo() }
        val before = queue.find(original)
        assertEquals(COOL to Stage.Ready, before?.recipe to before?.stage)
        assertEquals(before, queue.ensureRegistered(original))
        assertEquals(listOf(before), queue.frames.first())
    }

    @Test fun startsWithTheRecipeThatCameWithIt() = test {
        // Nothing has used the queue yet, so its recovery sees the file first.
        val first = original("CAM_1_1.dng")
        assertEquals(COOL, queue.ensureRegistered(first, COOL)?.recipe)
        assertEquals(COOL, queue.ensureRegistered(first, WARM)?.recipe)

        assertEquals(COOL, queue.ensureRegistered(original("CAM_2_1.dng"), COOL)?.recipe)
        assertEquals(WARM, queue.ensureRegistered(original("CAM_3_1.dng"))?.recipe)
        restart()
        assertEquals(listOf(WARM, COOL, COOL), queue.frames.first().map { it.recipe })
    }

    @Test fun aRecoveryAfterAFailureUsesTheRecipeThatWasAskedFor() = test {
        val sql = database.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER broken BEFORE INSERT ON frames BEGIN SELECT RAISE(ABORT, 'Broken'); END")
        val original = original("CAM_1_1.dng")
        assertNotNull(runCatching { queue.ensureRegistered(original, COOL) }.exceptionOrNull())
        sql.execSQL("DROP TRIGGER broken")
        // Any call can be the first that works again, and it registers whatever it finds.
        assertEquals(COOL, queue.find(original)?.recipe)

        // That settled it, so another file by that name has nothing to do with it.
        queue.delete(original)
        original("CAM_1_1.dng")
        assertEquals(WARM, queue.ensureRegistered(original)?.recipe)
    }

    @Test fun aDeletedOriginalDoesNotComeBack() = test {
        val original = original("CAM_1_1.dng")
        queue.ensureRegistered(original)
        queue.delete(original)
        assertNull(queue.ensureRegistered(original))
        assertEquals(emptyList<QueueFrame>(), queue.frames.first())
    }

    @Test fun aFrameThatIsBeingDeletedIsOutOfReach() = test {
        val original = original("CAM_1_1.dng")
        queue.ensureRegistered(original)
        // Keeps the row, as the deletion can't be completed.
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER broken BEFORE DELETE ON frames BEGIN SELECT RAISE(ABORT, 'Broken'); END",
        )
        assertTrue(runCatching { queue.delete(original) }.exceptionOrNull() is IOException)
        assertTrue(database.queue().all().single().deleting)

        original("CAM_1_1.dng")
        // Every call tries to complete the deletion first, and takes the file along.
        assertNull(queue.find(original))
        assertNull(queue.withFrame<Unit>(original) { throw AssertionError("Used a frame that is being deleted") })
        original("CAM_1_1.dng")
        assertNull(queue.ensureRegistered(original))
        assertEquals(1, database.queue().all().size)
    }

    @Test fun aDeletionWaitsForAFrameWithoutItsOriginal() = test {
        val original = original("CAM_1_1.dng")
        queue.ensureRegistered(original)
        queue.developNext { photo() }
        assertTrue(original.delete())
        restart()
        assertTrue(queue.find(original)!!.originalMissing)

        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val save = async {
            queue.withFrame(original) {
                started.complete(Unit)
                finish.await()
                it.number
            }
        }
        started.await()
        val deletion = async { queue.delete(original) }
        assertNotNull(queue.find(original))
        assertFalse(deletion.isCompleted)
        finish.complete(Unit)
        assertEquals(1L, save.await())
        deletion.await()
        assertNull(queue.find(original))
    }

    @Test fun developsADamagedScanAgain() = test {
        val original = original("CAM_1_1.dng")
        queue.ensureRegistered(original)
        queue.developNext { photo() }
        val damaged = queue.find(original)!!.scan!!
        queue.invalidateScan(original, damaged)
        assertEquals(Stage.Waiting to null, queue.find(original)!!.run { stage to scan })
        assertFalse(damaged.jpeg.exists())
        assertEquals(DevelopmentOutcome.Developed, queue.developNext { photo() })

        // By now it is another one, which stays.
        val repaired = queue.find(original)
        queue.invalidateScan(original, damaged)
        assertEquals(repaired, queue.find(original))
        assertTrue(repaired!!.scan!!.jpeg.exists())
    }

    @Test fun takesOverAnOldRecipeOnlyWithANewFrame() = test {
        val first = original("CAM_1_1.dng")
        old.recipes[first.name] = COOL
        old.recipes["CAM_0_1.dng"] = COOL
        assertEquals(COOL, queue.find(first)?.recipe)
        assertEquals(emptyMap<String, String>(), old.recipes)

        queue.develop(first, WARM)
        old.recipes[first.name] = COOL // As if it couldn't be removed.
        restart()
        assertEquals(WARM, queue.find(first)?.recipe)
        assertEquals(emptyMap<String, String>(), old.recipes)
    }

    @Test fun registeringWithoutARecipeKeepsTheOldOne() = test {
        val legacy = original("CAM_1_1.dng")
        val other = original("CAM_2_1.dng")
        for (file in listOf(legacy, other)) old.recipes[file.name] = COOL
        // This is what recovers, so it finds both.
        assertEquals(COOL, queue.ensureRegistered(legacy)?.recipe)
        assertEquals(emptyMap<String, String>(), old.recipes)
        assertEquals(COOL, queue.find(other)?.recipe)
    }

    /** As if the app stopped right after the camera had finished the file. */
    @Test fun aRecoveryUsesTheRecipeThatWasNotedWithTheOriginal() = test {
        val original = original("CAM_1_1.dng")
        val bytes = original.readBytes()
        notes.write(original, COOL)
        old.recipes[original.name] = WARM
        assertEquals(COOL, queue.find(original)?.recipe)
        assertArrayEquals(bytes, original.readBytes())
        assertEquals(emptyList<String>(), notesLeft())
    }

    @Test fun aNoteStaysUntilTheFrameHasItsRecipe() = test {
        val sql = database.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER broken BEFORE INSERT ON frames BEGIN SELECT RAISE(ABORT, 'Broken'); END")
        val original = original("CAM_1_1.dng")
        notes.write(original, COOL)
        repeat(2) {
            assertNotNull(runCatching { queue.ensureRegistered(original, COOL) }.exceptionOrNull())
            restart()
        }
        assertEquals(listOf("CAM_1_1.recipe"), notesLeft())
        sql.execSQL("DROP TRIGGER broken")
        assertEquals(COOL, queue.frames.first().single().recipe)
        assertEquals(emptyList<String>(), notesLeft())
    }

    @Test fun aRecoveryRemovesOnlyTheNotesThatNobodyNeeds() = test {
        val first = original("CAM_1_1.dng")
        queue.ensureRegistered(first)
        notes.write(first, COOL) // As if the app had stopped before it could be removed.
        notes.write(File(originals, "CAM_2_1.dng"), COOL) // Its original never came to be.
        val third = File(originals, "CAM_3_1.dng")
        val unfinished = original("CAM_3_1.part") // The camera is about to finish it.
        notes.write(third, COOL)
        restart()
        assertEquals(WARM, queue.find(first)?.recipe)
        assertEquals(listOf("CAM_3_1.recipe"), notesLeft())

        assertTrue(unfinished.renameTo(third))
        assertEquals(COOL, queue.ensureRegistered(third)?.recipe)
        assertEquals(emptyList<String>(), notesLeft())
    }

    @Test fun aHalfWrittenNoteDoesNotCount() = test {
        val original = original("CAM_1_1.dng")
        File(originals, "CAM_1_1.recipe").writeText(COOL)
        assertEquals(WARM, queue.find(original)?.recipe)
        assertEquals(emptyList<String>(), notesLeft())
    }

    @Test fun aRequestedRecipeGoesBeforeTheOldOne() = test {
        val original = original("CAM_1_1.dng")
        old.recipes[original.name] = COOL
        assertEquals(WARM, queue.ensureRegistered(original, WARM)?.recipe)
    }

    private fun restart() {
        queue = FrameQueue(database, originals, WARM, old)
    }

    private val notes get() = RecipeNotes(originals)

    private fun notesLeft() = originals.list().orEmpty().filter { it.endsWith(".recipe") }

    private fun original(name: String) = File(originals, name).apply { writeText("The negative $name") }

    private fun test(body: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(30_000) { body() } }
}
