package com.camapp.probe.queue

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val MIB = 1L shl 20

/** When the queue says that there is room for another photo. */
class QueueRoomTest {
    private val runs = mutableListOf<Run>()

    @get:Rule val folder = TemporaryFolder()

    /** One run of the app on [originals], with [freeBytes] left on the phone. */
    private inner class Run(val originals: File = folder.newFolder()) {
        var freeBytes = Long.MAX_VALUE
        val database = QueueDatabase.open(InstrumentationRegistry.getInstrumentation().targetContext, originals)
        val queue = FrameQueue(database, originals, "1 warm") { freeBytes }

        init {
            runs += this
        }

        suspend fun register(name: String) {
            val original = File(originals, name).apply { writeText("The negative $name") }
            assertNotNull(queue.ensureRegistered(original))
        }

        /** What is on disk right now, for the next run. */
        fun snapshot(): File = folder.newFolder().also { originals.copyRecursively(it, overwrite = true) }
    }

    @After fun closeDatabases() = runs.forEach { it.database.close() }

    @Test fun keepsRoomForEveryUnfinishedScan() = test {
        val app = Run()
        // The shutter asks without waiting, and has to get the same answer.
        suspend fun assertRoom(expected: Boolean, bytes: Long) {
            assertEquals(expected, app.queue.hasRoomNow(bytes))
            assertEquals(expected, app.queue.hasRoom(bytes))
        }
        app.freeBytes = (30 + 64 + 256) * MIB
        assertRoom(true, 30 * MIB)
        assertRoom(false, 30 * MIB + 1)

        app.register("CAM_1_1.dng")
        assertRoom(false, 30 * MIB)
        app.freeBytes += 64 * MIB
        assertRoom(true, 30 * MIB)

        // A finished scan has taken its space already.
        app.queue.developNext { photo() }
        app.freeBytes -= 64 * MIB
        assertRoom(true, 30 * MIB)

        // And one that failed gets none.
        app.register("CAM_2_1.dng")
        assertRoom(false, 30 * MIB)
        app.queue.developNext { throw IOException() }
        assertRoom(true, 30 * MIB)
    }

    /** The shutter can come before the recovery, and then it must not count on space that is spoken for. */
    @Test fun keepsRoomEvenBeforeItKnowsHowManyScansAreUnfinished() = test {
        val app = Run()
        repeat(3) { app.register("CAM_${it + 1}_1.dng") }
        val next = Run(app.snapshot())
        next.freeBytes = (30 + 3 * 64 + 64 + 256) * MIB
        assertTrue(next.queue.hasRoomNow(30 * MIB))
        next.freeBytes--
        assertFalse(next.queue.hasRoomNow(30 * MIB))

        // Until then a finished one counts too.
        app.queue.developNext { photo() }
        val last = Run(app.snapshot())
        last.freeBytes = (30 + 2 * 64 + 64 + 256) * MIB
        assertFalse(last.queue.hasRoomNow(30 * MIB))
        last.queue.frames.first()
        assertTrue(last.queue.hasRoomNow(30 * MIB))
    }

    @Test fun keepsRoomForEveryOriginalWhileTheDatabaseFails() = test {
        val app = Run()
        app.register("CAM_1_1.dng")
        app.queue.developNext { photo() }
        app.freeBytes = (30 + 64 + 256) * MIB
        assertTrue(app.queue.hasRoomNow(30 * MIB))

        val sql = app.database.openHelper.writableDatabase
        sql.execSQL("ALTER TABLE frames RENAME TO hidden")
        app.queue.setPaused(true) // Goes through, but nobody can count the frames after it.
        assertFalse(app.queue.hasRoomNow(30 * MIB))
        app.freeBytes += 64 * MIB
        assertTrue(app.queue.hasRoomNow(30 * MIB))

        sql.execSQL("ALTER TABLE hidden RENAME TO frames")
        app.freeBytes -= 64 * MIB
        app.queue.setPaused(false)
        assertTrue(app.queue.hasRoomNow(30 * MIB))
    }

    private fun test(body: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(30_000) { body() } }
}
