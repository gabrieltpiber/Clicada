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
import com.camapp.probe.queue.Kept
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.Look
import com.camapp.probe.render.NeutralRenderer
import com.camapp.probe.resources.AndroidPhone
import com.camapp.probe.resources.Phone
import com.camapp.probe.resources.ResourceState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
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
private const val ORIGINAL_UNAVAILABLE = "Original unavailable. It is no longer on this phone."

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
 * original into a JPEG on a background thread, see [renderJpeg]. [openExport] opens the file that an
 * original is copied to, and must empty it. Closing that has to fail if it is known that the copy didn't get
 * there. [publish] adds a JPEG to Gallery under the name it is given, unless the same file is there.
 * [cleanPending] removes what a crash during that left behind, and is called once on a background thread. [renderPart] is like [render], but makes the pixels of a part of
 * the photo for the [inspector]. [isPublished] tells whether Gallery has a JPEG, or throws an exception if
 * it can't. [savedLook] keeps the [newPhotoLook], and [negatives] the originals. [openImport] opens a file to
 * import, which fails if nothing comes from there for [stallMillis], see [ProviderInput].
 */
internal class DarkroomModel(
    app: Application,
    private val saved: SavedStateHandle,
    queue: FrameQueue,
    phone: Phone = AndroidPhone(app),
    private val render: RenderScan = ::renderJpeg,
    private val openExport: (Uri) -> OutputStream? = app.contentResolver::openToReplace,
    private val publish: (String, ByteArray) -> PublishResult = app.contentResolver::publishJpeg,
    cleanPending: () -> Unit = { app.contentResolver.cleanPendingJpegs(app.packageName) },
    intake: Intake = Intake.of(queue),
    renderPart: RenderPart = ::renderRegion,
    private val isPublished: (ByteArray) -> Boolean = app.contentResolver::hasJpeg,
    private val savedLook: NewPhotoLook = NewPhotoLook(File(app.noBackupFilesDir, "new-photo-look.txt")),
    val negatives: Negatives = Negatives(app.noBackupFilesDir, roomToDevelop = queue::hasRoomNow),
    private val openImport: (Uri) -> InputStream? = app.contentResolver::openInputStream,
    private val stallMillis: Long = IMPORT_STALL_MILLIS,
) : AndroidViewModel(app) {
    /** The one that Android calls. It looks for exactly these parameters, so a default won't do. */
    constructor(app: Application, saved: SavedStateHandle) : this(app, saved, queueOf(app))

    /**
     * What photos start with when they are taken or imported. Change it with [chooseNewPhotoLook]. Null
     * for the first moment, until it has been read.
     */
    var newPhotoLook by mutableStateOf<Look?>(null)
        private set

    /** Says that a restart won't bring back the [newPhotoLook], as long as that is so. */
    var newPhotoLookProblem by mutableStateOf<Notice?>(null)
        private set

    /** Goes up with each [chooseNewPhotoLook]. */
    private var lookChoices = 0

    private val readingLook = viewModelScope.launch {
        val last = withContext(preferences) { savedLook.read() }
        if (newPhotoLook == null) newPhotoLook = last
    }

    private var opening: Job? = null
    private var development: Job? = null

    /** Whether the user has left the app. An open photo then waits like the queue, as nobody watches the heat. */
    private var hidden = false

    /** Whether an open photo is being deleted. Until that is done, the queue mustn't start on it. */
    private var deletingOpen = false

    var frame by mutableStateOf<Frame?>(null)
        private set

    /** How far the open [frame] is with its render, or null before the first band and once it is over. */
    var progress by mutableStateOf<RenderProgressState?>(null)
        private set

    /** The film to go back to while the open frame shows Neutral for comparison. */
    private var film by mutableStateOf<Frame?>(null)

    /** The recipe of the film that the open frame is compared with, or null outside a comparison. */
    val compared: Recipe? get() = film?.recipe
    val comparing: Boolean get() = film != null

    /**
     * What the open photo would change to if the user confirms it, as its own look is no longer
     * [offered][Look.offered] and couldn't be picked again. Survives rotation, but not process death.
     */
    var replacement by mutableStateOf<Recipe?>(null)
        private set

    /** The neutral scan of the open negative, once there is one. With it, comparing again is instant. */
    private var neutral: Scan.Ready? = null

    /**
     * The recipe that the queue has said it has for the open negative, which never has grain. Null as long
     * as an answer is on its way, so that a request never counts on another one that can still fail.
     */
    private var confirmed: Recipe? = null

    /**
     * Says that the open photo won't reopen with its look or its grain, as long as that is so. It stands
     * beside [status], where a running task or its result would hide it.
     */
    var unremembered by mutableStateOf<Notice?>(null)
        private set

    /**
     * The last thing that the queue was asked to do with each photo, until it has answered. It can be closed
     * by then, and even open again: that forgets the request, so an answer to it no longer matters.
     */
    private val requests = mutableMapOf<Negative, Any>()

    /**
     * What storage got in the way of, for the roll to show. It stands beside [status] for the same reason,
     * until the user tries again or leaves the roll.
     */
    var trouble by mutableStateOf<Notice?>(null)
        private set

    /** The closed photo that the [trouble] is about, if it is about one. */
    private var troubled: Negative? = null

    /** Looks for the scan on screen in Gallery. */
    private var savedCheck: Job? = null
    private var checkedScan: Scan.Ready? = null

    /**
     * Keyed by the frame each status belongs to, or null for the roll. A task that finishes after its
     * screen was left reports there, not on whatever screen is open by then.
     */
    private var statuses by mutableStateOf(emptyMap<Negative?, Status>())

    /** The status of the screen that is open now. */
    val status: Status? get() = statuses[frame?.negative]

    /** Whether the open screen is copying or saving. Development carries on independently. */
    val busy: Boolean get() = status is Task

    private val desk = QueueDesk(
        queue,
        intake,
        phone,
        viewModelScope,
        render = { file, recipe, onProgress ->
            withContext(renders) {
                render(file, recipe, { ensureActive() }, NeutralRenderer.DEFAULT_THREADS, onProgress)
            }
        },
        onTrouble = { reportTrouble(it) },
    )

    /** Looks closer at the open photo. Start with [inspect]. */
    val inspector = GrainInspector(saved, viewModelScope, renders, desk, renderPart) { frame }

    /** The roll, newest first, or null until it has been read. */
    val queueFrames: StateFlow<List<QueueFrame>?> get() = desk.frames

    /** Whether the user has paused the queue. Heat and memory are in [resources]. */
    val queuePaused: StateFlow<Boolean> get() = desk.paused
    val resources: StateFlow<ResourceState> get() = desk.resources
    val queueProblem: StateFlow<QueueProblem?> get() = desk.problem

    /** Originals that are safe, but that storage has kept off the roll so far. */
    val waitingToJoin: StateFlow<Set<File>> get() = desk.waitingToJoin

    /**
     * What went wrong with photos that were just taken, whichever screen that was on. The roll and the camera
     * show it until the user [leaves the roll][leaveRoll] or the camera takes the next one.
     */
    val captureProblems: StateFlow<List<CaptureProblem>> get() = desk.captureProblems

    init {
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
        if (hidden) {
            development?.cancel()
            progress = null
        } else {
            frame?.takeIf { it.scan == Scan.Developing }?.let { startRender(it) }
            catchUp()
        }
        inspector.setPaused(hidden)
    }

    /** For when the user is back, who may have made room on the phone or changed the album in Gallery. */
    private fun catchUp() {
        if (newPhotoLookProblem != null) newPhotoLook?.let { chooseNewPhotoLook(it) }
        val open = frame?.takeUnless { comparing } ?: return
        val scan = open.scan as? Scan.Ready ?: return
        if (unremembered != null) remember(open.negative, scan)
        checkSaved(scan)
    }

    fun onMemoryPressure() = desk.checkResources()

    fun pauseQueue() {
        clearTrouble()
        desk.setPaused(true)
    }

    fun resumeQueue() {
        clearTrouble()
        desk.setPaused(false)
    }

    /** Carries on after a [queueProblem]. */
    fun retryQueue() = desk.retry()

    fun retryFrame(number: Long) {
        clearTrouble()
        desk.retryFrame(number)
    }

    /**
     * Has photos start with [look] from now on, also after a restart. Those that were already taken keep
     * what they have. If storage fails, the [newPhotoLookProblem] says so, and choosing it again tries again.
     */
    fun chooseNewPhotoLook(look: Look) {
        require(look.offered) { "${look.label} can't be picked any more." }
        newPhotoLook = look
        val choice = ++lookChoices
        viewModelScope.launch {
            // To its end even if the darkroom closes, and one at a time, so that the last choice stays.
            val written = withContext(NonCancellable + preferences) {
                unlessStorageFails {
                    savedLook.write(look)
                    true
                } ?: false
            }
            // How an earlier one went doesn't matter any more, as the last one replaces it.
            if (choice == lookChoices) newPhotoLookProblem = if (written) null else lookNotSaved(look)
        }
    }

    /**
     * Puts a finished original on the roll, to start with the [look] that was chosen when it was taken.
     * Unless that was [noted] beside it, the user hears that the look needs a check. Can be called from any
     * thread, even once this is cleared.
     */
    fun registerCapture(file: File, look: Look, noted: Boolean = true) {
        desk.enlistLater(file, Recipe(look))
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
     * nothing while the roll is busy.
     */
    fun deleteFrame(number: Long) {
        if (statuses[null] is Task) return
        val negative = queueFrames.value?.find { it.number == number }?.negative
        // One that is still opening may be the same.
        if (frame == null || frame?.negative == negative) {
            deletingOpen = frame != null || opening?.isActive == true
            closeFrame()
        }
        if (negative != null) forgetRequest(negative)
        val rendering = development.takeIf { frame == null }
        perform(
            origin = null,
            Task.Delete,
            failure = { "Photo ${frameLabel(number)} couldn't be deleted completely. clicada will try again." },
        ) {
            try {
                rendering?.cancelAndJoin() // It may still be reading the original.
                desk.delete(number)
            } finally {
                deletingOpen = false
                updateEditing()
            }
            if (negative != null) statuses -= negative
            "Photo ${frameLabel(number)} deleted."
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
                start(found.negative, found.recipe, found.scan)
            } else {
                opening = null
                updateEditing()
            }
        }
    }

    /** Lets the queue carry on, unless a photo is open or about to be. */
    private fun updateEditing() {
        desk.setEditing(frame != null || opening?.isActive == true || deletingOpen)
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
        val open = frame
        if (open != null && open.negative == negative && open.recipe != recipe) {
            revise { recipe }
        } else {
            cancelOpening()
            start(negative, recipe)
        }
    }

    /**
     * The work of [develop], which is done at once if there is a [scan] with that recipe. The [opening]
     * job ends with it, so this must not cancel that.
     */
    private fun start(negative: Negative, recipe: Recipe, scan: Scan.Ready? = null) {
        desk.setEditing(true)
        val open = frame?.takeIf { it.negative == negative }
        if (open == null) {
            // After process death, the microscope goes back to its place in the photo that was open.
            if (saved.get<String>(OPEN_FRAME) != negative.file.name) inspector.close()
            forgetFrame()
            forgetRequest(negative) // Of the last time that it was open.
        }
        // During a comparison, the last scan of the film rather than the Neutral on screen.
        val finished = scan ?: film?.finished ?: open?.finished
        if (open == null || open.recipe != recipe) {
            film = null
        } else if (open.scan !is Scan.Failed) {
            return
        }
        if (!comparing) keepOpen(negative, recipe)
        show(negative, recipe, finished)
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
    fun choose(look: Look) = revise { Recipe.of(look, it.grain, it.adjustments) }

    /** Turns grain on or off in the open frame. Does nothing to a neutral render. */
    fun setGrain(on: Boolean) = revise { Recipe.of(it.look, on, it.adjustments) }

    /** Changes the adjustments of the open frame. Does nothing to a neutral render. */
    fun adjust(adjustments: Adjustments) = revise { Recipe.of(it.look, it.grain, adjustments) }

    fun resetAdjustments() = adjust(Adjustments())

    /** Goes ahead with the [replacement], unless the original has gone missing since. */
    fun confirmReplacement() {
        val next = replacement ?: return
        replacement = null
        if (hasOriginal()) switchTo(next)
    }

    fun cancelReplacement() {
        replacement = null
    }

    /**
     * Whether the original of the open photo is still there, and says so if it isn't. Then its last scan
     * is all that is left, and has to stay. Looks at the file, as the queue only notices on a restart.
     */
    private fun hasOriginal(): Boolean {
        val negative = frame?.negative ?: return false
        if (negative.file.isFile) return true
        if (!busy) statuses += negative to Notice(ORIGINAL_UNAVAILABLE, failed = true)
        return false
    }

    /**
     * Starts from the current recipe, as the screen may not have caught up with the last change.
     * During a comparison that is the film's, not the Neutral it is compared with. If its look couldn't
     * be picked again, another one only becomes the [replacement].
     */
    private fun revise(change: (Recipe) -> Recipe) {
        val current = (film ?: frame ?: return).recipe
        val next = change(current)
        if (current.look.offered || next.look == current.look) {
            switchTo(next)
        } else {
            replacement = next.takeIf { hasOriginal() }
        }
    }

    /**
     * Changes the recipe of the open frame. That ends a comparison, without rendering the film again if
     * it is about to change.
     */
    private fun switchTo(next: Recipe) {
        val open = frame ?: return
        val base = film ?: open
        when {
            comparing && next == open.recipe -> keepNeutral(open)
            comparing && next == base.recipe -> {
                cancelOpening()
                compare()
            }
            else -> {
                cancelOpening()
                if (base.recipe.grain && next == base.recipe.copy(grain = false)) dropGrain(base.negative)
                start(base.negative, next)
            }
        }
    }

    /**
     * Has a photo whose grain was turned off open without it from now on, even if it last came out with
     * another look. Doesn't wait until the smooth scan is there, as the photo or the app may be closed
     * before that.
     */
    private fun dropGrain(negative: Negative) {
        val request = newRequest(negative)
        viewModelScope.launch {
            withContext(NonCancellable) {
                val dropped = desk.dropGrain(negative.file)
                if (requests.remove(negative, request) && frame?.negative == negative) {
                    unremembered = if (dropped) null else lookNotKept()
                }
            }
        }
    }

    /** Takes the place of any earlier one for the open [negative]. Its answer only counts while it is in [requests]. */
    private fun newRequest(negative: Negative): Any {
        confirmed = null
        return Any().also { requests[negative] = it }
    }

    /** Has the last request for [negative] end unnoticed, and takes back what the roll says about it. */
    private fun forgetRequest(negative: Negative) {
        requests -= negative
        if (troubled == negative) clearTrouble()
    }

    /**
     * Ends a comparison on the Neutral in [open]. Its render carries on, unless it failed and has to
     * start over.
     */
    private fun keepNeutral(open: Frame) {
        cancelOpening()
        dismissNotice()
        film = null
        keepOpen(open.negative, open.recipe)
        when (open.scan) {
            is Scan.Ready -> {
                remember(open.negative, open.scan)
                checkSaved(open.scan)
            }
            is Scan.Failed -> show(open.negative, open.recipe, open.finished)
            Scan.Developing -> Unit // Remembered once it is ready.
        }
    }

    /**
     * Shows the open film as Neutral, or goes back from there to the film. A finished film is back at
     * once. An unfinished one starts over, as only one render runs at a time. A comparison is never
     * remembered: reopening the photo or the app brings back the film.
     */
    fun compare() {
        val back = film
        if (back != null) {
            film = null
            show(back.negative, back.recipe, back.finished)
        } else {
            val open = frame?.takeIf { it.recipe.film } ?: return
            inspector.close() // It has a comparison of its own.
            film = open
            show(open.negative, Recipe(Look.Neutral), open.finished)
        }
    }

    /**
     * Looks closer at the photo on screen, or goes back to the whole frame. See [GrainInspector.open]. A
     * comparison of the whole frame ends, as the microscope looks at the film. If the whole frame is still
     * [getting its grain][Frame.growingGrain], that is turned off, or the microscope would have to wait.
     */
    fun inspect(mode: InspectionMode, fx: Float = .5f, fy: Float = .5f) {
        // Ending the comparison can leave no scan, if the film was never finished. This one is as large.
        val scan = frame?.shown
        if (mode != InspectionMode.Frame) {
            if (comparing) compare()
            // Back to the smooth scan. If the photo has none in this look yet, one doesn't take long.
            if (frame?.growingGrain == true) setGrain(false)
        }
        inspector.open(mode, scan, fx, fy)
    }

    /** Changes what is on screen, and lets the [inspector] catch up. */
    private fun place(next: Frame) {
        frame = next
        progress = null
        inspector.update()
    }

    /** Puts [recipe] on screen, from a scan that is still around, here or in the queue, or else from a new render. */
    private fun show(negative: Negative, recipe: Recipe, finished: Scan.Ready?) {
        development?.cancel()
        dismissNotice()
        replacement = null // It was meant for what was there until now.
        val ready = listOfNotNull(finished, neutral).find { it.recipe == recipe }
        if (ready != null) {
            finish(negative, ready)
            return
        }
        val developing = Frame(negative, recipe, Scan.Developing, finished)
        place(developing)
        if (!hidden) startRender(developing)
    }

    /** Finishes a frame that is [developing] and on screen, unless something else takes its place. */
    private fun startRender(developing: Frame) {
        val negative = developing.negative
        val recipe = developing.recipe
        development = viewModelScope.launch {
            desk.checkResources()
            // From the render's thread to this one. What arrives late is of a frame that is gone.
            val report = { done: Int, total: Int ->
                launch { if (frame === developing) progress = RenderProgressState(done, total) }
                Unit
            }
            val scan = try {
                withContext(renders) {
                    desk.cachedScan(negative.file, recipe) ?: run {
                        val pace = EditorPace(desk.resources, ensureActive = { ensureActive() }, report)
                        val jpeg = render(negative.file, recipe, pace::checkActive, pace.threads, pace::onProgress)
                        ensureActive()
                        decodeScan(recipe, jpeg)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Scan.Failed(refusal(e))
            } catch (_: OutOfMemoryError) {
                Scan.Failed("There isn't enough free memory. Close other apps and try again.")
            }
            // A render that fails after being cancelled throws its own error, not a cancellation.
            ensureActive()
            if (scan is Scan.Ready) {
                finish(negative, scan)
            } else {
                place(Frame(negative, recipe, scan, developing.finished))
            }
        }
    }

    /** Shows [scan]. Unless it is only for comparison, the photo opens with its recipe from now on. */
    private fun finish(negative: Negative, scan: Scan.Ready) {
        place(Frame(negative, scan.recipe, scan, scan))
        if (!scan.recipe.film) neutral = scan
        if (!comparing) {
            remember(negative, scan)
            checkSaved(scan)
        }
    }

    /**
     * Has the queue keep the recipe of [scan] and the scan itself, unless that was already done. Without
     * the scan, the queue would develop the photo with that recipe, but never with grain. So a loss of grain
     * is always reported, while the scan can still be saved to Gallery if the photo is open. Closing the
     * photo or the darkroom right away doesn't stop this.
     */
    private fun remember(negative: Negative, scan: Scan.Ready) {
        val smooth = scan.recipe.copy(grain = false)
        val known = smooth == confirmed
        val request = newRequest(negative)
        viewModelScope.launch {
            withContext(NonCancellable) {
                val kept = desk.keep(negative.file, scan.recipe, scan.jpeg, lookIsKnown = known)
                if (!requests.remove(negative, request)) return@withContext
                val grainLost = scan.recipe.grain && kept != Kept.Scan
                if (frame?.negative == negative) {
                    confirmed = smooth.takeIf { kept != Kept.Nothing }
                    unremembered = when {
                        grainLost -> grainNotKept()
                        kept == Kept.Nothing -> lookNotKept()
                        else -> null // The queue can make a smooth scan again.
                    }
                } else if (grainLost) {
                    reportTrouble(
                        "The grain of ${negative.label} couldn't be kept. Check free storage before you develop it again.",
                        about = negative,
                    )
                }
            }
        }
    }

    /** Finds out whether Gallery has [scan], as it may have been saved earlier, or deleted there since. */
    private fun checkSaved(scan: Scan.Ready) {
        savedCheck?.cancel()
        checkedScan = scan
        savedCheck = viewModelScope.launch {
            val there = withContext(Dispatchers.IO) {
                try {
                    isPublished(scan.jpeg)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null // Saving it looks again, and then says so.
                }
            }
            if (there != null) scan.saved = there
        }
    }

    /** What a save has found out beats a [checkSaved] that began before it was over. */
    private fun settleSaved(scan: Scan.Ready, saved: Boolean) {
        if (checkedScan === scan) savedCheck?.cancel()
        scan.saved = saved
    }

    /** Closes the open photo, or stops one that is about to open. */
    fun closeFrame() {
        cancelOpening()
        development?.cancel()
        dismissNotice()
        if (frame == null) clearTrouble() // The user has seen it on the roll.
        savedCheck?.cancel()
        for (key in listOf(OPEN_FRAME, OPEN_RECIPE)) saved.remove<Any>(key)
        frame = null
        progress = null
        inspector.close()
        forgetFrame()
        updateEditing()
    }

    /** For when the user goes back from the roll to the camera, having seen what went wrong. */
    fun leaveRoll() {
        closeFrame() // One may still be about to open.
        dismissCaptureProblems()
    }

    /** Drops what is only true of the negative that was open until now. */
    private fun forgetFrame() {
        film = null
        replacement = null
        neutral = null
        confirmed = null
        unremembered = null
        // Its request goes on, as the roll has to say if that loses its grain.
    }

    /** A running task stays, so its result is there on return. */
    private fun dismissNotice() {
        if (status is Notice) statuses -= frame?.negative
    }

    fun importDng(source: Uri) = perform(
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
    fun saveJpeg(negative: Negative, scan: Scan.Ready) = perform(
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

    fun exportOriginal(negative: Negative, target: Uri) = perform(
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

    fun pickerMissing() {
        statuses += frame?.negative to Notice("This phone has no app for choosing files.", failed = true)
    }

    /** Tells the user on the roll, now or once they are back there. What is [about] a photo ends once it is opened again. */
    private fun reportTrouble(text: String, about: Negative? = null) {
        trouble = Notice(text, failed = true)
        troubled = about
    }

    private fun clearTrouble() {
        trouble = null
        troubled = null
    }

    /** Runs [work] unless [origin] is already busy, then reports the message it returns there. */
    private fun perform(
        origin: Negative?,
        task: Task,
        failure: (Exception) -> String,
        work: suspend () -> String,
    ) {
        if (statuses[origin] is Task) return
        statuses += origin to task
        viewModelScope.launch {
            val notice = try {
                Notice(work())
            } catch (e: CancellationException) {
                statuses -= origin
                throw e
            } catch (e: Exception) {
                Notice(failure(e), failed = true)
            }
            // Without its task, the photo has been deleted in the meantime, and nobody would see this.
            if (statuses[origin] == task) statuses += origin to notice
        }
    }
}

/** The only queue of the [app]. Its default recipe never changes, whatever new photos are to start with. */
internal fun queueOf(app: Application): FrameQueue =
    FrameQueue.of(app, Recipe().format(), Recipes(File(app.noBackupFilesDir, "recipes")))

private fun lookNotKept() =
    Notice("clicada couldn't remember the look of this photo. Check free storage.", failed = true)

private fun grainNotKept() = Notice(
    "clicada couldn't keep this photo with its grain. Save the JPEG before you close it, or free up storage and come back.",
    failed = true,
)

private fun lookNotSaved(look: Look) = Notice(
    "New photos start as ${look.label} only until clicada restarts. Check free storage, then choose it again.",
    failed = true,
)

/** What Gallery calls the JPEG of [negative] made with [recipe]. */
internal fun jpegName(negative: Negative, recipe: Recipe): String {
    val grain = if (recipe.grain) "_Grain" else ""
    val adjusted = if (recipe.adjusted) "_Adjusted" else ""
    return "${negative.file.nameWithoutExtension}_${recipe.look.label}$grain$adjusted.jpg"
}

/** The DNG reader words its IllegalArgumentExceptions for people. Other messages are for developers. */
private fun refusal(error: Exception) = when (error) {
    is TooWarmException -> error.reason
    is StalledException -> error.message
    is IllegalArgumentException -> error.message
    else -> null
} ?: "The file couldn't be read."
