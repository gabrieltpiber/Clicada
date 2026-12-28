package com.camapp.probe

import android.graphics.Bitmap
import android.os.PowerManager.THERMAL_STATUS_MODERATE
import android.os.PowerManager.THERMAL_STATUS_NONE
import android.os.PowerManager.THERMAL_STATUS_SEVERE
import androidx.test.platform.app.InstrumentationRegistry
import com.camapp.probe.queue.FrameQueue
import com.camapp.probe.queue.QueueDatabase
import com.camapp.probe.queue.Stage
import com.camapp.probe.resources.COOLING_MS
import com.camapp.probe.resources.ResourceGate
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val TIMEOUT_MILLIS = 30_000L
private const val NEVER = 3_600_000L
private const val RECIPE = "warm"

/** Works on a real queue. The thread of each test stands in for the main thread. */
class DevelopmentWorkerTest {
    private val phone = FakePhone()
    private val gate = ResourceGate(phone)
    private val editorOpen = MutableStateFlow(false)
    private val cameraOpen = MutableStateFlow(false)
    private lateinit var originals: File
    private lateinit var database: QueueDatabase
    private lateinit var queue: FrameQueue
    private lateinit var worker: DevelopmentWorker

    /** The number of each frame whose render has begun. It ends with the next of [results]. */
    private val started = Channel<Long>(Channel.UNLIMITED)
    private val results = Channel<Result<ByteArray>>(Channel.UNLIMITED)

    /** The threads of each render that has [started]. */
    private val threads = CopyOnWriteArrayList<Int>()

    @get:Rule val folder = TemporaryFolder()

    @Before fun openAnEmptyQueue() {
        originals = folder.newFolder()
        // Elsewhere, so that a test can take the originals away.
        database = QueueDatabase.open(
            InstrumentationRegistry.getInstrumentation().targetContext,
            folder.newFolder(),
        )
        queue = FrameQueue(database, originals, RECIPE)
        gate.setVisible(true)
    }

    @After fun closeDatabase() = database.close()

    @Test fun developsEachFrameOnceAndThenWaitsForMore() = test {
        start()
        register(1)
        assertEquals(1L, started.receive())
        register(2) // Changes the strip in the middle of a render.
        assertQuiet()
        finish()
        assertEquals(2L, started.receive())
        finish()
        awaitStage(2, Stage.Ready)
        assertQuiet()

        register(3)
        assertEquals(3L, started.receive())
        finish()
        awaitStage(3, Stage.Ready)
        assertEquals(Stage.Ready, frame(1).stage)
    }

    @Test fun stopsForWhateverGetsInTheWayAndThenResumes() = test {
        register(1)
        register(2)
        start()
        assertEquals(1L, started.receive())

        interrupt(stop = { editorOpen.value = true }, resume = { editorOpen.value = false })
        interrupt(stop = { gate.setVisible(false) }, resume = { gate.setVisible(true) })
        interrupt(stop = { queue.setPaused(true) }, resume = { queue.setPaused(false) })
        interrupt(stop = { setLowMemory(true) }, resume = { setLowMemory(false) })
        interrupt(
            stop = {
                phone.thermalStatus = THERMAL_STATUS_SEVERE
                gate.refresh()
            },
            resume = {
                phone.thermalStatus = THERMAL_STATUS_NONE
                gate.refresh()
                assertQuiet()
                coolDown()
            },
        )

        finish()
        awaitStage(1, Stage.Ready)
        assertNull(worker.problem.value)
    }

    @Test fun takesFewerThreadsOnAWarmPhoneAndNoneOnOneThatIsTooWarm() = test {
        for (number in 1..4) register(number)
        start()
        assertEquals(1L, started.receive())
        phone.thermalStatus = THERMAL_STATUS_MODERATE
        gate.refresh() // Which leaves the render that has begun alone.
        assertQuiet()
        assertEquals(Stage.Developing, frame(1).stage)
        finish()
        assertEquals(2L, started.receive())
        assertEquals(listOf(5, 3), threads)

        phone.thermalStatus = THERMAL_STATUS_SEVERE
        gate.refresh()
        awaitStage(2, Stage.Waiting)
        assertQuiet()
        phone.thermalStatus = THERMAL_STATUS_NONE
        gate.refresh()
        assertQuiet()
        coolDown()
        assertEquals(2L, started.receive())
        finish()
        assertEquals(3L, started.receive())
        assertEquals(listOf(5, 3, 5, 5), threads)
    }

    @Test fun takesFewerThreadsWhileTheCameraIsOpen() = test {
        register(1)
        register(2)
        cameraOpen.value = true
        start()
        assertEquals(1L, started.receive())
        cameraOpen.value = false
        finish()
        assertEquals(2L, started.receive())
        assertEquals(listOf(3, 5), threads)
    }

    @Test fun startsNothingWhileThePhoneOrTheEditorIsInTheWay() = test {
        register(1)
        gate.setVisible(false)
        editorOpen.value = true
        start()
        assertQuiet()
        gate.setVisible(true)
        assertQuiet()
        editorOpen.value = false
        assertEquals(1L, started.receive())
    }

    @Test fun looksAtThePhoneAgainBeforeEachFrame() = test {
        register(1)
        register(2)
        start()
        assertEquals(1L, started.receive())
        phone.lowMemory = true // The gate doesn't know yet, as its next sample is still to come.
        finish()
        awaitStage(1, Stage.Ready)
        assertQuiet()
        assertTrue(gate.state.value.lowMemory)

        setLowMemory(false)
        assertEquals(2L, started.receive())
    }

    @Test fun givesUpOnceMemoryKeepsRunningLow() = test {
        register(1)
        register(2)
        start()
        // A frame that gets through starts the count over.
        repeat(2) { runOutOfMemory(1) }
        assertEquals(1L, started.receive())
        finish()
        repeat(2) { runOutOfMemory(2) }
        assertNull(worker.problem.value)
        runOutOfMemory(2)
        worker.problem.first { it == QueueProblem.Memory }
        assertQuiet()

        worker.retry()
        assertNull(worker.problem.value)
        assertEquals(2L, started.receive())
        finish()
        awaitStage(2, Stage.Ready)
    }

    @Test fun givesUpOnceRendersKeepRunningOutOfMemory() = test {
        register(1)
        register(2)
        start()
        for (number in listOf(1L, 2L, 1L)) { // Each goes to the end of the queue.
            assertNull(worker.problem.value)
            assertEquals(number, started.receive())
            results.send(Result.failure(OutOfMemoryError()))
        }
        worker.problem.first { it == QueueProblem.Memory }
        assertQuiet()
        for (number in 1L..2L) assertEquals(Stage.Waiting to null, frame(number).run { stage to failure })

        worker.retry()
        assertEquals(2L, started.receive())
        finish()
        awaitStage(2, Stage.Ready)
        assertNull(worker.problem.value)
    }

    @Test fun onlyAFinishedScanStartsTheCountOver() = test {
        for (number in 1..3) register(number)
        start()
        repeat(2) { runOutOfMemory(1) }

        // Nothing is left to develop by the time the queue looks.
        assertEquals(1L, started.receive())
        editorOpen.value = true
        awaitStage(1, Stage.Waiting)
        pauseBeforeTheNextFrame()
        editorOpen.value = false
        queue.paused.first { it }
        assertQuiet()
        queue.setPaused(false)

        assertEquals(1L, started.receive())
        interrupt(stop = { queue.setPaused(true) }, resume = { queue.setPaused(false) })
        queue.develop(negative(1), "cool") // Goes to the end of the queue.
        assertEquals(2L, started.receive())
        queue.delete(negative(2))
        assertEquals(3L, started.receive())
        results.send(Result.failure(IllegalArgumentException("Too small.")))
        awaitStage(3, Stage.Failed)
        assertNull(worker.problem.value)

        runOutOfMemory(1)
        worker.problem.first { it == QueueProblem.Memory }
    }

    @Test fun blamesMemoryOnlyIfNothingElseIsInTheWay() = test {
        register(1)
        start()
        assertEquals(1L, started.receive())
        repeat(3) {
            interrupt(
                stop = {
                    editorOpen.value = true
                    setLowMemory(true)
                },
                resume = {
                    setLowMemory(false)
                    editorOpen.value = false
                },
            )
        }
        repeat(3) {
            interrupt(
                stop = {
                    setLowMemory(true)
                    gate.setVisible(false) // The gate keeps saying that memory is low.
                },
                resume = {
                    phone.lowMemory = false
                    gate.setVisible(true)
                },
            )
        }
        repeat(3) {
            interrupt(
                stop = {
                    phone.thermalStatus = THERMAL_STATUS_SEVERE
                    setLowMemory(true)
                },
                resume = {
                    phone.thermalStatus = THERMAL_STATUS_NONE
                    setLowMemory(false)
                    coolDown()
                },
            )
        }
        assertNull(worker.problem.value)
    }

    @Test fun waitsForTheUserAfterAStorageFailure() = test {
        loseStorage()
        start(storageRetryMillis = NEVER)
        worker.problem.first { it == QueueProblem.Storage }
        restoreStorage()
        assertQuiet()

        worker.retry()
        assertEquals(1L, started.receive())
        assertNull(worker.problem.value)
    }

    @Test fun recoversFromAStorageFailureByItself() = test {
        loseStorage()
        start(storageRetryMillis = 200)
        worker.problem.first { it == QueueProblem.Storage }
        restoreStorage()

        assertEquals(1L, started.receive())
        finish()
        worker.problem.first { it == null }
    }

    @Test fun keepsAStorageProblemUntilAScanIsFinished() = test {
        loseStorage()
        start(storageRetryMillis = 200)
        worker.problem.first { it == QueueProblem.Storage }
        pauseBeforeTheNextFrame()
        restoreStorage()
        queue.paused.first { it }
        assertQuiet()
        assertEquals(QueueProblem.Storage, worker.problem.value)

        queue.setPaused(false)
        assertEquals(1L, started.receive())
        interrupt(stop = { queue.setPaused(true) }, resume = { queue.setPaused(false) })
        assertEquals(QueueProblem.Storage, worker.problem.value)
        finish()
        worker.problem.first { it == null }
    }

    @Test fun doesNotMistakeABugForAStorageProblem() = test {
        register(1)
        phone.onMemoryCheck = { error("A bug") }
        worker = worker()
        val failure = runCatching { worker.run() }.exceptionOrNull()
        assertEquals("A bug", failure?.message)
        assertNull(worker.problem.value)
    }

    @Test fun cancellingTheWorkerPutsItsFrameBack() = test {
        register(1)
        val work = start()
        assertEquals(1L, started.receive())
        assertEquals(Stage.Developing, frame(1).stage)

        work.cancelAndJoin()
        assertEquals(Stage.Waiting to null, frame(1).run { stage to failure })
        assertNull(worker.problem.value)

        start()
        assertEquals(1L, started.receive())
        finish()
        awaitStage(1, Stage.Ready)
    }

    @Test fun carriesOnAfterAFailedFrameAndRetriesItWhenAsked() = test {
        register(1)
        register(2)
        start()
        assertEquals(1L, started.receive())
        results.send(Result.failure(IllegalArgumentException("Too small.")))
        assertEquals(2L, started.receive())
        finish()
        awaitStage(2, Stage.Ready)
        assertEquals(Stage.Failed to "Too small.", frame(1).run { stage to failure })
        assertNull(worker.problem.value)
        assertQuiet()

        queue.develop(negative(1), RECIPE)
        assertEquals(1L, started.receive())
        finish()
        awaitStage(1, Stage.Ready)
    }

    private fun worker(storageRetryMillis: Long = NEVER) =
        DevelopmentWorker(queue, gate, editorOpen, cameraOpen, storageRetryMillis) { frame, threads ->
            this.threads += threads
            started.send(frame.number)
            results.receive().getOrThrow()
        }

    private fun CoroutineScope.start(storageRetryMillis: Long = NEVER): Job {
        worker = worker(storageRetryMillis)
        return launch { worker.run() }
    }

    private fun negative(number: Int) = File(originals, "CAM_${number}_1.dng")

    private suspend fun register(number: Int) {
        val original = negative(number).apply { writeText("A negative") }
        assertEquals(number.toLong(), queue.ensureRegistered(original)?.number)
    }

    private suspend fun finish() = results.send(Result.success(photo()))

    private suspend fun frame(number: Long) = queue.frames.first().single { it.number == number }

    private suspend fun awaitStage(number: Long, stage: Stage) {
        queue.frames.first { frames -> frames.any { it.number == number && it.stage == stage } }
    }

    /** Fails if another render begins. */
    private suspend fun assertQuiet() = assertNull(withTimeoutOrNull(300) { started.receive() })

    /** Interrupts the render of frame 1, and expects that same frame again afterwards. */
    private suspend fun interrupt(stop: suspend () -> Unit, resume: suspend () -> Unit) {
        stop()
        awaitStage(1, Stage.Waiting)
        assertQuiet()
        resume()
        assertEquals(1L, started.receive())
    }

    /** Lets the render of a frame begin, and memory run low until it has stopped. */
    private suspend fun runOutOfMemory(number: Long) {
        assertEquals(number, started.receive())
        setLowMemory(true)
        awaitStage(number, Stage.Waiting)
        setLowMemory(false)
    }

    private fun setLowMemory(low: Boolean) {
        phone.lowMemory = low
        gate.refresh()
    }

    /** Lets the minute without heat pass. */
    private fun coolDown() {
        phone.uptime += COOLING_MS
        gate.refresh()
    }

    /**
     * Pauses the queue the next time that the gate samples the phone. If that is the worker, it has
     * just seen a frame that waits, and the queue then has none for it.
     */
    private fun pauseBeforeTheNextFrame() {
        phone.onMemoryCheck = {
            phone.onMemoryCheck = {}
            thread { runBlocking { queue.setPaused(true) } }.join()
        }
    }

    /** The queue can't tell which originals are gone, so it refuses to work at all. */
    private fun loseStorage() = assertTrue(originals.delete())

    private fun restoreStorage() {
        val unfinished = File(folder.newFolder(), "originals").apply { mkdir() }
        File(unfinished, "CAM_1_1.dng").writeText("A negative")
        assertTrue(unfinished.renameTo(originals)) // At once, or the queue might find it empty.
    }

    private fun test(body: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(TIMEOUT_MILLIS) {
            body()
            coroutineContext.cancelChildren()
        }
    }
}

private fun photo(): ByteArray {
    val bitmap = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888)
    return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
}
