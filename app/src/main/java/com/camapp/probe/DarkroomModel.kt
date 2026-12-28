package com.camapp.probe

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.camapp.probe.Negatives.Negative
import com.camapp.probe.queue.FrameQueue
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.BackendStore
import com.camapp.probe.render.CameraKit
import com.camapp.probe.render.FilmBody
import com.camapp.probe.render.GrainTexture
import com.camapp.probe.render.Look
import com.camapp.probe.render.NeutralRenderer
import com.camapp.probe.render.Optic
import com.camapp.probe.resources.AndroidPhone
import com.camapp.probe.resources.Phone
import com.camapp.probe.resources.ResourceState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

private const val OPEN_FRAME = "open"
private const val OPEN_RECIPE = "recipe"
internal const val ORIGINAL_UNAVAILABLE = "Original unavailable. It is no longer on this phone."

/** How long an import waits for the app that keeps the file. */
private const val IMPORT_STALL_MILLIS = 30_000L

// Shared by the whole process, because a copy or the current step of a render can outlive the screen
// that started it. The next one has to wait for it, whether it is for the editor or for the queue.
private val renders = Dispatchers.IO.limitedParallelism(1)
private val imports = Dispatchers.IO.limitedParallelism(1)
private val preferences = Dispatchers.IO.limitedParallelism(1)

/** There is nothing to copy, and no point in trying again. */
private class PhotoGone : IOException()

/** A photo to open with a [recipe], and its [scan] with that one if it has been read already. */
private class Opening(val negative: Negative, val recipe: Recipe, val scan: Scan.Ready? = null)

/**
 * The darkroom's state. It survives rotation, and reopens the same frame with the same recipe after
 * process death. Other than that, a photo opens as it last came out. It only has grain then if that scan
 * is still there, so that opening a photo never makes anyone wait for grain.
 *
 * The [queue] develops the roll while no photo is open and the [phone] allows it. [render] turns an
 * original into a JPEG on a background thread, see [renderJpeg]. [renderOpen] does the same for the open photo
 * and previews it, see [renderScan]. [openExport] opens the file that an
 * original is copied to, and must empty it. Closing that has to fail if it is known that the copy didn't get
 * there. [publish] adds a JPEG to Gallery under the name it is given, unless the same file is there.
 * [cleanPending] removes what a crash during that left behind, and is called once on a background thread. [renderPart] is like [render], but makes the pixels of a part of
 * the photo for the [inspector]. [isPublished] tells whether Gallery has a JPEG, or throws an exception if
 * it can't. [savedLook] keeps the [newPhotoLook], [savedKit] the [cameraKit], and [negatives] the originals.
 * [openImport] opens a file to
 * import, which fails if nothing comes from there for [stallMillis], see [ProviderInput].
 */
internal class DarkroomModel(
    app: Application,
    private val saved: SavedStateHandle,
    queue: FrameQueue,
    phone: Phone = AndroidPhone(app),
    render: RenderJpeg = ::renderJpeg,
    renderOpen: RenderScan = ::renderScan,
    private val openExport: (Uri) -> OutputStream? = app.contentResolver::openToReplace,
    private val publish: (String, ByteArray) -> PublishResult = app.contentResolver::publishJpeg,
    cleanPending: () -> Unit = { app.contentResolver.cleanPendingJpegs(app.packageName) },
    intake: Intake = Intake.of(queue),
    renderPart: RenderPart = ::renderRegion,
    isPublished: (ByteArray) -> Boolean = app.contentResolver::hasJpeg,
    private val savedLook: NewPhotoLook = NewPhotoLook(File(app.noBackupFilesDir, "new-photo-look.txt")),
    val negatives: Negatives = Negatives(app.noBackupFilesDir, roomToDevelop = queue::hasRoomNow),
    private val openImport: (Uri) -> InputStream? = app.contentResolver::openInputStream,
    private val stallMillis: Long = IMPORT_STALL_MILLIS,
    private val savedKit: NewPhotoKit = NewPhotoKit(File(app.noBackupFilesDir, "camera-kit.txt")),
) : AndroidViewModel(app) {
    /** The one that Android calls. It looks for exactly these parameters, so a default won't do. */
    constructor(app: Application, saved: SavedStateHandle) : this(app, saved, queueOf(app))

    /**
     * What photos start with when they are taken or imported. Change it with [chooseNewPhotoLook]. Null
     * for the first moment, until it has been read.
     */
    var newPhotoLook by mutableStateOf<Look?>(null)
        private set

    /**
     * The camera that photos are taken with from now on. Change it with [chooseCameraKit]. It is the usual one until
     * the last choice has been read, which is no later than the [newPhotoLook] is there. Imports don't get it.
     */
    var cameraKit by mutableStateOf(CameraKit())
        private set

    private var lookProblem by mutableStateOf<Notice?>(null)
    private var kitProblem by mutableStateOf<Notice?>(null)

    /** Says that a restart won't bring back the [newPhotoLook] or the [cameraKit], as long as that is so. */
    val newPhotoLookProblem: Notice? get() = lookProblem ?: kitProblem

    /** Go up with each [chooseNewPhotoLook] and [chooseCameraKit]. */
    private var lookChoices = 0
    private var kitChoices = 0

    private val readingLook = viewModelScope.launch {
        val (look, kit) = withContext(preferences) { savedLook.read() to savedKit.read() }
        if (kitChoices == 0) cameraKit = kit // First, as the camera waits for the look.
        if (newPhotoLook == null) newPhotoLook = look
    }

    private var opening: Job? = null

    /** Whether the user has left the app. An open photo then waits like the queue, as nobody watches the heat. */
    private var hidden = false

    /** Whether an open photo is being deleted. Until that is done, the queue mustn't start on it. */
    private var deletingOpen = false

    /** The open photo, with all that is only true of that one. Null while the roll is on screen. */
    private var session by mutableStateOf<OpenSession?>(null)
    val frame: Frame? get() = session?.frame

    /**
     * The recipe of the print that the open frame is compared with, or null outside a comparison. What it is
     * compared with is the recipe of the [frame].
     */
    val compared: Recipe? get() = session?.compared
    val comparing: Boolean get() = compared != null

    /**
     * Whether the print makes way for how the photo was taken, see [compareOriginal]. That can be Neutral too, so the
     * recipe of the [frame] alone doesn't tell this from [compare].
     */
    val showingOriginal: Boolean get() = session?.showingOriginal == true

    /**
     * What the open photo was taken or imported with, whatever has been made of it since. A photo that was on the
     * roll before Clicada kept this has the recipe from when it began to. Null while no photo is open, for the first
     * moment, and if storage fails.
     */
    val originalRecipe: Recipe? get() = session?.originalRecipe

    /**
     * What the open photo would change to if the user confirms it, as its own look is no longer
     * [offered][Look.offered] and couldn't be picked again. Survives rotation, but not process death.
     */
    val replacement: Recipe? get() = session?.replacement

    /**
     * Says that the open photo won't reopen with its look or its grain, as long as that is so. It stands
     * beside [status], where a running task or its result would hide it.
     */
    val unremembered: Notice? get() = session?.unremembered

    private val tasks = TaskLedger(viewModelScope) { frame?.negative }

    /** The status of the screen that is open now. */
    val status: Status? get() = tasks.status

    /** Whether the open screen is copying or saving. Development carries on independently. */
    val busy: Boolean get() = status is Task

    /** See [TaskLedger.trouble]. */
    val trouble: Notice? get() = tasks.trouble

    private val requests = LastRequests(viewModelScope)

    private val activeRenders = ActiveRenders()

    /**
     * Whether a render is running right now, for the queue, the open photo or the [inspector]. One that waits
     * for its turn, isn't allowed to begin or finds its scan ready doesn't count.
     */
    val developing: StateFlow<Boolean> get() = activeRenders.any

    private val desk = QueueDesk(
        queue,
        intake,
        phone,
        viewModelScope,
        render = { file, recipe, threads, onProgress ->
            withContext(renders) {
                activeRenders.track { render(file, recipe, { ensureActive() }, threads, onProgress) }
            }
        },
        onTrouble = { tasks.reportTrouble(it) },
    )

    private val renderer = EditorRenderer(desk, renders)

    /** Looks closer at the open photo. Start with [inspect]. */
    val inspector = GrainInspector(
        saved,
        viewModelScope,
        renderer,
        render = { file, recipe, region, checkActive, threads, onProgress ->
            activeRenders.track { renderPart(file, recipe, region, checkActive, threads, onProgress) }
        },
    ) { frame }

    private val tools = EditorTools(
        viewModelScope,
        desk,
        tasks,
        requests,
        inspector,
        renderer,
        render = { file, recipe, checkActive, threads, onProgress ->
            activeRenders.track { renderOpen(file, recipe, checkActive, threads, onProgress) }
        },
        isPublished,
        keepOpen = ::keepOpen,
    )

    /** The roll, newest first, or null until it has been read. */
    val queueFrames: StateFlow<List<QueueFrame>?> get() = desk.frames

    /** Whether the user has paused the queue. Heat and memory are in [resources]. */
    val queuePaused: StateFlow<Boolean> get() = desk.paused
    val resources: StateFlow<ResourceState> get() = desk.resources
    val queueProblem: StateFlow<QueueProblem?> get() = desk.problem

    /** Originals that are safe, but that storage has kept off the roll so far. */
    val waitingToJoin: StateFlow<Set<File>> get() = desk.waitingToJoin

    /** The number that the next photo gets, or null until that is known. It never goes back, even after a deletion. */
    val nextFrameNumber: StateFlow<Long?> get() = desk.nextFrameNumber

    /**
     * What went wrong with photos that were just taken, whichever screen that was on. The roll and the camera
     * show it until the user [leaves the roll][leaveRoll] or the camera takes the next one.
     */
    val captureProblems: StateFlow<List<CaptureProblem>> get() = desk.captureProblems

    init {
        NeutralRenderer.cloudBackends.keepIn(BackendStore.of(app))
        viewModelScope.launch(Dispatchers.IO) { cleanPending() }
        saved.get<String>(OPEN_FRAME)?.let { name ->
            val last = saved.get<String>(OPEN_RECIPE)?.let { Recipe.parse(it) }
            load {
                val negative = withContext(Dispatchers.IO) { negatives.find(name) }
                when {
                    negative == null -> leftover(File(app.noBackupFilesDir, name))
                    last != null -> Opening(negative, last)
                    else -> asItWas(negative)
                }
            }
        }
    }

    override fun onCleared() = desk.close()

    /** Whether the app is on screen. Once it no longer is, nothing develops until it is back. */
    fun setVisible(visible: Boolean) {
        desk.setVisible(visible) // First, so that whatever carries on knows how warm the phone is by now.
        if (hidden == !visible) return
        hidden = !visible
        session?.setPaused(hidden)
        inspector.setPaused(hidden)
        // The user may have made room on the phone.
        if (hidden) return
        if (lookProblem != null) newPhotoLook?.let { chooseNewPhotoLook(it) }
        if (kitProblem != null) chooseCameraKit(cameraKit)
    }

    /** Whether the camera is running or about to, which the queue then leaves some cores for. */
    fun setCameraOpen(open: Boolean) = desk.setCameraOpen(open)

    fun onMemoryPressure() {
        session?.trimMemory()
        desk.checkResources()
    }

    fun pauseQueue() {
        tasks.clearTrouble()
        desk.setPaused(true)
    }

    fun resumeQueue() {
        tasks.clearTrouble()
        desk.setPaused(false)
    }

    /** Carries on after a [queueProblem]. */
    fun retryQueue() = desk.retry()

    fun retryFrame(entry: QueueFrame) {
        tasks.clearTrouble()
        desk.retryFrame(entry.original)
    }

    /**
     * Has photos start with [look] from now on, also after a restart. Those that were already taken keep
     * what they have. If storage fails, the [newPhotoLookProblem] says so, and choosing it again tries again.
     */
    fun chooseNewPhotoLook(look: Look) {
        require(look.offered) { "${look.label} can't be picked any more." }
        newPhotoLook = look
        val choice = ++lookChoices
        store({ savedLook.write(look) }) { written ->
            // How an earlier one went doesn't matter any more, as the last one replaces it.
            if (choice == lookChoices) lookProblem = if (written) null else lookNotSaved(look)
        }
    }

    /**
     * Has the camera work as [kit] from now on, also after a restart. That changes no photo that is there already.
     * If storage fails, it is as with [chooseNewPhotoLook].
     */
    fun chooseCameraKit(kit: CameraKit) {
        cameraKit = kit
        val choice = ++kitChoices
        store({ savedKit.write(kit) }) { written ->
            if (choice == kitChoices) kitProblem = if (written) null else kitNotSaved()
        }
    }

    /** Calls [write] in the background, and then [report] with whether storage took it. */
    private fun store(write: () -> Unit, report: (Boolean) -> Unit) {
        viewModelScope.launch {
            // To its end even if the darkroom closes, and one at a time, so that the last choice stays.
            val written = withContext(NonCancellable + preferences) {
                unlessStorageFails {
                    write()
                    true
                } ?: false
            }
            report(written)
        }
    }

    /**
     * Puts a finished original on the roll, to start with the whole [recipe] that it was taken with, which stays
     * its [originalRecipe]. Unless that was [noted] beside it, the user hears that the look needs a check. Can be
     * called from any thread, even once this is cleared.
     */
    fun registerCapture(file: File, recipe: Recipe, noted: Boolean = true) {
        desk.enlistLater(file, recipe)
        if (!noted) reportCaptureProblem(CaptureProblem.LookNotNoted)
    }

    /** Adds to the [captureProblems]. Can be called from any thread, even once this is cleared. */
    fun reportCaptureProblem(problem: CaptureProblem) = desk.report(problem)

    /** For when the user has seen the [captureProblems]. Can be called from any thread. */
    fun dismissCaptureProblems() = desk.dismissCaptureProblems()

    /** Opens a frame of the roll. Without its original, only the scan that the queue made is left. */
    fun open(entry: QueueFrame) = develop(entry.negative)

    /**
     * Deletes a photo for good, and closes it first. Waits for what is still copying or saving it. Does
     * nothing while the roll is busy. Goes by the original of [entry], even if that has another number by now.
     */
    fun deleteFrame(entry: QueueFrame) {
        if (tasks.isBusy(null)) return
        val negative = entry.negative
        // One that is still opening may be the same.
        if (frame == null || frame?.negative == negative) {
            deletingOpen = frame != null || opening?.isActive == true
            closeFrame()
        }
        forgetRequest(negative)
        tasks.perform(
            origin = null,
            Task.Delete,
            // Neither notice has the number, as another photo can have that by now.
            failure = { "The photo couldn't be deleted completely. Clicada will try again." },
        ) {
            try {
                // Waits for a render of the photo that has only just been dropped, as that has borrowed the original.
                desk.delete(entry.original)
            } finally {
                deletingOpen = false
                updateEditing()
            }
            tasks.forget(negative)
            "Photo deleted."
        }
    }

    /** Opens a frame with the last recipe that worked for it. The [frame] changes once that is read. */
    fun develop(negative: Negative) {
        if (frame?.negative == negative) cancelOpening() else load { asItWas(negative) }
    }

    private suspend fun asItWas(negative: Negative): Opening {
        val grainy = desk.grainScan(negative.file)
        return Opening(negative, grainy?.recipe ?: desk.recipeOf(negative.file) ?: Recipe(), grainy)
    }

    /** What to open once [original] is missing: the scan that the queue has of it, if any. */
    private suspend fun leftover(original: File): Opening? {
        val entry = desk.find(original) ?: return null
        val recipe = entry.scan?.let { Recipe.parse(it.recipe) } ?: return null
        return Opening(entry.negative, recipe)
    }

    /** Opens what [find] returns, if anything. */
    private fun load(find: suspend () -> Opening?) {
        cancelOpening()
        desk.setEditing(true)
        opening = viewModelScope.launch {
            val found = find()
            if (found != null) {
                start(found)
            } else {
                opening = null
                updateEditing()
            }
        }
    }

    /** Lets the queue carry on, unless a photo is open or about to be. */
    private fun updateEditing() {
        desk.setEditing(session != null || opening?.isActive == true || deletingOpen)
    }

    private fun cancelOpening() {
        opening?.cancel()
        opening = null
    }

    /**
     * Opens a frame, or changes the recipe of the open one, and renders it. Whatever was still
     * rendering is dropped. Asking again for what is already there or on its way changes nothing.
     * Another recipe ends a comparison, but trying its failed render again doesn't. It may have to be
     * confirmed first, see [replacement].
     */
    fun develop(negative: Negative, recipe: Recipe) {
        val open = session?.takeIf { it.negative == negative }
        when {
            open == null -> {
                cancelOpening()
                start(Opening(negative, recipe))
            }
            open.frame.recipe != recipe -> revise { recipe }
            else -> {
                cancelOpening()
                open.develop(recipe)
            }
        }
    }

    /** Opens a photo in place of any other. The [opening] job ends with this, so it must not cancel that. */
    private fun start(next: Opening) {
        desk.setEditing(true)
        // After process death, the microscope goes back to its place in the photo that was open.
        if (saved.get<String>(OPEN_FRAME) != next.negative.file.name) inspector.close()
        tasks.dismissNotice() // While its screen is still the open one.
        session?.close()
        forgetRequest(next.negative) // Of the last time that it was open.
        val opened = OpenSession(tools, next.negative, next.recipe, next.scan, paused = hidden)
        session = opened
        opened.begin()
    }

    /** Has the darkroom reopen [negative] with [recipe] after process death. */
    private fun keepOpen(negative: Negative, recipe: Recipe) {
        saved[OPEN_FRAME] = negative.file.name
        saved[OPEN_RECIPE] = recipe.format()
    }

    /**
     * Changes the look of the open frame. Grain and adjustments stay between films, but not through
     * Neutral. It may have to be confirmed first, see [replacement].
     */
    fun choose(look: Look) = revise { it.revised(look = look) }

    /** Turns grain on or off in the open frame, see [Recipe.grainy]. Does nothing to a neutral render. */
    fun setGrain(on: Boolean) = revise { if (on) it.grainy else it.smooth }

    /** Has the grain of the open frame made in another way. Does nothing if it has none. */
    fun setGrainTexture(texture: GrainTexture) = revise { it.revised(texture = texture) }

    /** Changes the adjustments of the open frame. Does nothing to a neutral render. */
    fun adjust(adjustments: Adjustments) = revise { it.revised(adjustments = adjustments) }

    fun resetAdjustments() = adjust(Adjustments())

    /** Prints the open frame as if on the film of [body]. The rest of its kit stays, and so does the [cameraKit]. */
    fun chooseBody(body: FilmBody) = reviseKit { it.copy(body = body) }

    /** Prints the open frame as if through [optic]. The rest of its kit stays, and so does the [cameraKit]. */
    fun chooseOptic(optic: Optic) = reviseKit { it.copy(optic = optic) }

    /** A photo without a kit counts as taken with the usual one. It only gets one, and its crop, if that changes. */
    private fun reviseKit(change: (CameraKit) -> CameraKit) = revise {
        val kit = it.kit ?: CameraKit()
        val next = change(kit)
        if (next == kit) it else it.copy(kit = next)
    }

    /** Goes back to the [originalRecipe], grain and adjustments included. Does nothing as long as that isn't known. */
    fun resetPrint() {
        val original = originalRecipe ?: return
        revise { original }
    }

    /** Goes ahead with the [replacement], unless the original has gone missing since. */
    fun confirmReplacement() = switchTo(session?.takeReplacement())

    fun cancelReplacement() {
        session?.cancelReplacement()
    }

    /** Has the open photo change, or asks the user first. See [OpenSession.propose]. */
    private fun revise(change: (Recipe) -> Recipe) = switchTo(session?.propose(change))

    private fun switchTo(next: Recipe?) {
        if (next == null) return
        cancelOpening()
        session?.switchTo(next)
    }

    /** Has the last request for [negative] end unnoticed, and takes back what the roll says about it. */
    private fun forgetRequest(negative: Negative) {
        requests.forget(negative)
        tasks.clearTrouble(about = negative)
    }

    /**
     * Shows the open film as Neutral, or goes back from there to the film. A finished film is back at
     * once. An unfinished one starts over, as only one render runs at a time. A comparison is never
     * remembered: reopening the photo or the app brings back the film.
     */
    fun compare() {
        session?.compare()
    }

    /**
     * Like [compare], but with the [originalRecipe] in place of Neutral. From a comparison with one, this and
     * [compare] go to the other. Does nothing if the photo still is as it was taken.
     */
    fun compareOriginal() {
        session?.compareOriginal()
    }

    /**
     * Looks closer at the photo on screen, or goes back to the whole frame. See [GrainInspector.open]. A
     * comparison of the whole frame ends, as the microscope looks at the film. If the whole frame is still
     * [getting its grain][Frame.growingGrain], that is turned off, or the microscope would have to wait.
     */
    fun inspect(mode: InspectionMode, fx: Float = .5f, fy: Float = .5f) {
        val before = frame?.shown
        if (mode != InspectionMode.Frame) {
            session?.endComparison()
            // Back to the smooth scan. If the photo has none in this look yet, one doesn't take long.
            if (frame?.growingGrain == true) setGrain(false)
        }
        // Ending the comparison can leave no scan, if the film was never finished. The one from before is as large,
        // unless it is an original that another kit has cropped.
        val scan = before?.takeIf { it.recipe.kit == frame?.recipe?.kit } ?: frame?.shown
        inspector.open(mode, scan, fx, fy)
    }

    private fun settleSaved(scan: Scan.Ready, saved: Boolean) {
        session?.dropCheck(scan)
        scan.saved = saved
    }

    /** Closes the open photo, or stops one that is about to open. */
    fun closeFrame() {
        cancelOpening()
        tasks.dismissNotice()
        if (session == null) tasks.clearTrouble() // The user has seen it on the roll.
        for (key in listOf(OPEN_FRAME, OPEN_RECIPE)) saved.remove<Any>(key)
        session?.close()
        session = null
        inspector.close()
        updateEditing()
    }

    /** For when the user goes back from the roll to the camera, having seen what went wrong. */
    fun leaveRoll() {
        closeFrame() // One may still be about to open.
        dismissCaptureProblems()
    }

    fun importDng(source: Uri) = tasks.perform(
        origin = null,
        Task.Import,
        failure = { "Not imported. ${refusal(it)}" },
    ) {
        readingLook.join()
        val recipe = Recipe(newPhotoLook ?: factoryLook) // Now, as the copy takes a while.
        desk.takeStock() // The app may have only just started, after Android stopped it behind the file picker.
        val enlisted = ProviderInput(stallMillis) { openImport(source) }.lend(imports) {
            desk.enlist(negatives.admit(it, recipe), recipe)
        }
        if (enlisted) "Imported. Open it to see the photo."
        else "Imported. The original is safe." // What keeps it off the roll is up to waitingToJoin.
    }

    /**
     * Saves the very JPEG that [scan] previews, whatever the frame has moved on to since. Once it is in
     * Gallery, saving it again only brings it back if it was deleted there.
     */
    fun saveJpeg(negative: Negative, scan: Scan.Ready) = tasks.perform(
        origin = negative,
        Task.SaveJpeg,
        failure = {
            when (it) {
                is PhotoGone -> "This photo has been deleted."
                is GalleryUnsure -> "Gallery can't say whether it already has this JPEG, so nothing was added. Try again."
                else -> "The ${scan.recipe.label} JPEG of ${negative.label} wasn't saved. Check free storage and try again."
            }
        },
    ) {
        val result = try {
            withContext(Dispatchers.IO) {
                desk.holding(negative.file) { publish(jpegName(negative, scan.recipe), scan.jpeg) } ?: throw PhotoGone()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            settleSaved(scan, false) // It may have been, but its copy can be gone by now.
            throw e
        }
        settleSaved(scan, true)
        when (result) {
            PublishResult.Published ->
                "${scan.recipe.label} JPEG of ${negative.label} saved to the $GALLERY_FOLDER album in Gallery."
            PublishResult.AlreadyThere -> "Already in the $GALLERY_FOLDER album in Gallery."
            PublishResult.InOldAlbum -> "Already in the $OLD_GALLERY_FOLDER album in Gallery."
        }
    }

    fun exportOriginal(negative: Negative, target: Uri) = tasks.perform(
        origin = negative,
        Task.ExportOriginal,
        failure = {
            if (it is PhotoGone) ORIGINAL_UNAVAILABLE
            else "The copy of ${negative.label} failed and may be incomplete. The original is still here."
        },
    ) {
        withContext(Dispatchers.IO) {
            desk.withOriginal(negative.file) { original ->
                checkNotNull(openExport(target)).use { output ->
                    original.inputStream().use { it.copyTo(output) }
                    output.flush()
                }
            } ?: throw PhotoGone()
        }
        "Original of ${negative.label} exported."
    }

    fun pickerMissing() = tasks.refuse("This phone has no app for choosing files.")
}

/** The only queue of the [app]. Its default recipe never changes, whatever new photos are to start with. */
internal fun queueOf(app: Application): FrameQueue =
    FrameQueue.of(app, Recipe().format(), Recipes(File(app.noBackupFilesDir, "recipes")))

private fun lookNotSaved(look: Look) = Notice(
    "New photos start as ${look.label} only until Clicada restarts. Check free storage, then choose it again.",
    failed = true,
)

private fun kitNotSaved() = Notice(
    "The camera keeps these settings only until Clicada restarts. Check free storage, then choose them again.",
    failed = true,
)

/** What Gallery calls the JPEG of [negative] made with [recipe]. */
internal fun jpegName(negative: Negative, recipe: Recipe): String {
    val grain = when {
        !recipe.grain -> ""
        recipe.texture == GrainTexture.Clouds -> "_Soft Grain"
        else -> "_Grain"
    }
    val adjusted = if (recipe.adjusted) "_Adjusted" else ""
    return "${negative.file.nameWithoutExtension}_${recipe.look.label}$grain$adjusted.jpg"
}

/** The DNG reader words its IllegalArgumentExceptions for people. Other messages are for developers. */
private fun refusal(error: Exception) = when (error) {
    is StalledException -> error.message
    is IllegalArgumentException -> error.message
    else -> null
} ?: "The file couldn't be read."
