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
import com.camapp.probe.queue.scanFiles
import com.camapp.probe.render.CameraKit
import com.camapp.probe.render.Look
import com.camapp.probe.render.Region
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder

internal const val AWAIT_MILLIS = 15_000L

/** Holds up whoever passes it until the test has seen what it wanted to. */
internal class Gate {
    private val reached = CountDownLatch(1)
    private val opened = CountDownLatch(1)

    fun pass() {
        reached.countDown()
        check(opened.await(2 * AWAIT_MILLIS, TimeUnit.MILLISECONDS)) { "Never opened." }
    }

    fun awaitArrival() = check(reached.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS)) { "Never reached." }

    fun open() = opened.countDown()
}

/** Sets up a darkroom with a real queue, on a made-up phone. Its renders take no time, unless a test brings others. */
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

    /** What the [queue] does the next time that it looks for free space. See [occupyQueue]. */
    @Volatile private var occupation: (() -> Unit)? = null

    /** How much space the [queue] finds. */
    @Volatile protected var freeBytes = Long.MAX_VALUE

    /** What comes between the files of a scan and its frame, see [scanFiles]. Also for the scans of the editor. */
    @Volatile protected var onWritten: () -> Unit = {}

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
        model = firstDarkroom()
        await { model.queueFrames.value } // Or its recovery could find what a test adds.
    }

    /** What each test starts with as its [model]. */
    protected open fun firstDarkroom(): DarkroomModel = darkroom()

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
        queue = FrameQueue(database, directory, Recipe().format(), oldRecipes, scanFiles(directory) { onWritten() }) {
            occupation?.invoke()
            freeBytes
        }
        intake = Intake(queue, background, retryMillis)
    }

    /** Has the next darkrooms use the queue that the app itself would, with a database of its own in [originals]. */
    protected fun startQueueOfTheApp() {
        queue = queueOf(app)
        intake = Intake(queue, background)
    }

    /**
     * Makes every other call to the [queue] wait, in the order they come, until what this returns is called.
     * So a test decides what comes in between, however fast the phone is.
     */
    protected fun occupyQueue(): () -> Unit {
        val reached = CountDownLatch(1)
        val released = CountDownLatch(1)
        occupation = {
            occupation = null
            reached.countDown()
            released.await(2 * AWAIT_MILLIS, TimeUnit.MILLISECONDS)
        }
        background.launch(Dispatchers.IO) { queue.hasRoom(0) } // Which asks for the free space while it has the queue.
        check(reached.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS)) { "Never reached." }
        return released::countDown
    }

    /** Holds up the next scan that the queue is given at the returned gate, when its frame is about to get it. */
    protected fun holdNextScan(): Gate = Gate().also {
        onWritten = {
            onWritten = {}
            it.pass()
        }
    }

    /**
     * Opens a darkroom that is closed again after the test. [develop] and [developPart] are all that most tests need
     * of a render. One that also needs the threads and the progress of the darkroom replaces [renderWhole] instead,
     * and [renderOpen] too if the open photo is to get its preview in another way than from its JPEG.
     * [atOnce] comes right after opening it, before anything that this began can have a result.
     */
    protected fun darkroom(
        saved: SavedStateHandle = SavedStateHandle(),
        publish: (String, ByteArray) -> PublishResult = app.contentResolver::publishJpeg,
        cleanPending: () -> Unit = {},
        develop: (File, Recipe, () -> Unit) -> ByteArray = ::render,
        developPart: (File, Recipe, Region, () -> Unit) -> Bitmap = ::renderRegion,
        isPublished: (ByteArray) -> Boolean = app.contentResolver::hasJpeg,
        savedLook: NewPhotoLook = NewPhotoLook(File(originals, "new-photo-look.txt")),
        negatives: Negatives = Negatives(originals, roomToDevelop = queue::hasRoomNow),
        openImport: (Uri) -> InputStream? = app.contentResolver::openInputStream,
        stallMillis: Long = AWAIT_MILLIS,
        renderWhole: RenderJpeg = { file, recipe, checkActive, threads, onProgress ->
            paces += Pace(threads, onProgress)
            develop(file, recipe, checkActive)
        },
        renderOpen: RenderScan = { file, recipe, checkActive, threads, onProgress ->
            decodeScan(recipe, renderWhole(file, recipe, checkActive, threads, onProgress))
        },
        atOnce: DarkroomModel.() -> Unit = {},
        openExport: (Uri) -> OutputStream? = app.contentResolver::openToReplace,
    ): DarkroomModel = onMain {
        val renderPart: RenderPart = { file, recipe, region, checkActive, threads, onProgress ->
            partPaces += Pace(threads, onProgress)
            developPart(file, recipe, region, checkActive)
        }
        DarkroomModel(
            app, saved, queue, phone, renderWhole, renderOpen, openExport, publish, cleanPending, intake, renderPart,
            isPublished, savedLook, negatives, openImport, stallMillis,
        ).also {
            darkrooms += it
            it.atOnce()
        }
    }.also { made -> await<Look> { made.newPhotoLook } } // It is read in the background.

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

    protected fun render(file: File, recipe: Recipe, checkActive: () -> Unit): ByteArray {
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

    protected fun capture(
        name: String,
        look: Look = checkNotNull(model.newPhotoLook),
        kit: CameraKit? = null,
    ): File = capture(name, Recipe(look, kit = kit))

    protected fun capture(name: String, recipe: Recipe): File {
        val file = File(originals, name).apply { writeText("The negative $name") }
        model.registerCapture(file, recipe)
        return file
    }

    /** Takes a photo with [recipe], and has the queue develop it. Most tests need no grain. */
    protected fun developed(name: String = "CAM_1_1.dng", recipe: Recipe = Recipe()): QueueFrame {
        show()
        capture(name, recipe)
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
        if (!::model.isInitialized) throw AssertionError("Timed out before there was a darkroom.")
        throw AssertionError("Timed out. Status: ${model.status?.text}, scan: ${model.frame?.scan}, " +
            "frames: ${model.queueFrames.value}")
    }

    protected fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
}
