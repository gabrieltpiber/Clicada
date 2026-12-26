package com.camapp.probe

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.util.Size
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import com.camapp.probe.queue.FrameQueue
import com.camapp.probe.queue.OldRecipes
import com.camapp.probe.queue.QueueDatabase
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.queue.Stage
import com.camapp.probe.render.Look
import com.camapp.probe.render.Region
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder

internal const val AWAIT_MILLIS = 15_000L

/** Sets up a darkroom with a real queue, on a made-up phone and with renders that take no time. */
internal abstract class QueuedDarkroom {
    protected val instrumentation = InstrumentationRegistry.getInstrumentation()
    protected val phone = FakePhone()
    protected lateinit var originals: File
    protected lateinit var app: Application
    protected lateinit var database: QueueDatabase
    protected lateinit var queue: FrameQueue
    protected lateinit var intake: Intake
    protected lateinit var model: DarkroomModel
    private val darkrooms = mutableListOf<DarkroomModel>()

    /** What the [intake] runs in. It outlives the darkrooms, but not the test. */
    protected val background = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    /** Counts the renders that were begun, for the queue and for the editor. */
    protected val renders = AtomicInteger()

    /** What a render was told besides what to make. The made-up ones have no bands, so a test reports them. */
    protected class Pace(val threads: Int, val onProgress: (done: Int, total: Int) -> Unit)

    /** The pace of each render that was begun, and of each part. */
    protected val paces = CopyOnWriteArrayList<Pace>()
    protected val partPaces = CopyOnWriteArrayList<Pace>()

    /** The original whose renders don't end until this changes. */
    @Volatile protected var stuck: File? = null

    /** How large the next photos come out. */
    @Volatile protected var scanSize = Size(120, 80)

    /** What the next renders throw instead of returning a photo. */
    @Volatile protected var failure: Throwable? = null

    @get:Rule val folder = TemporaryFolder()

    private class IsolatedApp(base: Context, private val originals: File) : Application() {
        init {
            attachBaseContext(base)
        }

        override fun getNoBackupFilesDir() = originals

        // Or the queue of the app would look for the real originals there.
        override fun getApplicationContext(): Context = this
    }

    @Before fun openAnEmptyDarkroom() {
        originals = folder.newFolder()
        app = IsolatedApp(instrumentation.targetContext.applicationContext, originals)
        database = QueueDatabase.open(instrumentation.targetContext, folder.newFolder())
        startQueue()
        model = darkroom()
        await { model.queueFrames.value } // Or its recovery could find what a test adds.
    }

    @After fun cleanUp() {
        stuck = null
        closeDarkrooms()
        runBlocking { background.coroutineContext.job.cancelAndJoin() }
        database.close()
        FrameQueue.forget(app) // Does nothing unless startQueueOfTheApp was called.
    }

    /** Recovers from what is on disk, as after a restart of the app. Close the darkrooms before. */
    protected fun startQueue(
        directory: File = originals,
        oldRecipes: OldRecipes? = null,
        retryMillis: Long = 500,
    ) {
        queue = FrameQueue(database, directory, Recipe().format(), oldRecipes)
        intake = Intake(queue, background, retryMillis)
    }

    /** Has the next darkrooms use the queue that the app itself would, with a database of its own in [originals]. */
    protected fun startQueueOfTheApp() {
        queue = queueOf(app)
        intake = Intake(queue, background)
    }

    protected fun darkroom(
        saved: SavedStateHandle = SavedStateHandle(),
        publish: (String, ByteArray) -> PublishResult = app.contentResolver::publishJpeg,
        cleanPending: () -> Unit = {},
        develop: (File, Recipe, () -> Unit) -> ByteArray = ::render,
        developPart: (File, Recipe, Region, () -> Unit) -> Bitmap = ::renderRegion,
        openExport: (Uri) -> OutputStream? = { app.contentResolver.openOutputStream(it, "wt") },
    ): DarkroomModel = onMain {
        val render: RenderScan = { file, recipe, checkActive, threads, onProgress ->
            paces += Pace(threads, onProgress)
            develop(file, recipe, checkActive)
        }
        val renderPart: RenderPart = { file, recipe, region, checkActive, threads, onProgress ->
            partPaces += Pace(threads, onProgress)
            developPart(file, recipe, region, checkActive)
        }
        DarkroomModel(app, saved, queue, phone, render, openExport, publish, cleanPending, intake, renderPart)
            .also { darkrooms += it }
    }

    /** Closes them as Android does, and waits for what they were doing, as the database may be closed next. */
    protected fun closeDarkrooms() {
        val jobs = darkrooms.map { it.viewModelScope.coroutineContext.job }
        onMain {
            val store = ViewModelStore()
            darkrooms.forEachIndexed { index, darkroom -> store.put("$index", darkroom) }
            store.clear()
        }
        runBlocking { jobs.forEach { it.join() } }
        darkrooms.clear()
    }

    private fun render(file: File, recipe: Recipe, checkActive: () -> Unit): ByteArray {
        renders.incrementAndGet()
        while (stuck == file) {
            checkActive()
            SystemClock.sleep(10)
        }
        failure?.let { throw it }
        val bitmap = Bitmap.createBitmap(scanSize.width, scanSize.height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFF000000.toInt() or (recipe.look.ordinal * 40))
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
    }

    protected fun show() = onMain { model.setVisible(true) }

    protected fun capture(name: String, look: Look = model.newPhotoLook): File {
        val file = File(originals, name).apply { writeText("The negative $name") }
        model.registerCapture(file, look)
        return file
    }

    protected fun developed(name: String = "CAM_1_1.dng"): QueueFrame {
        show()
        capture(name)
        return awaitStage(1, Stage.Ready)
    }

    protected fun frame(number: Long) = model.queueFrames.value?.find { it.number == number }

    protected fun awaitStage(number: Long, stage: Stage) = await { frame(number)?.takeIf { it.stage == stage } }

    protected fun <T : Any> await(read: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + AWAIT_MILLIS
        while (SystemClock.uptimeMillis() < deadline) {
            onMain(read)?.let { return it }
            SystemClock.sleep(10)
        }
        throw AssertionError("Timed out. Status: ${model.status?.text}, frames: ${model.queueFrames.value}")
    }

    protected fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
}
