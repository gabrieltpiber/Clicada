package com.camapp.probe

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.camapp.probe.Negatives.Negative
import com.camapp.probe.queue.Kept
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The last thing that the queue was asked to do with each photo, until it has answered. The photo can be closed
 * by then, and even open again: that has to [forget] the request, so an answer to it no longer matters.
 *
 * Call everything on the main thread, which [scope] has to run on too: nothing here is synchronized.
 */
internal class LastRequests(private val scope: CoroutineScope) {
    private val requests = mutableMapOf<Negative, Any>()

    /**
     * Makes a [request], which takes the place of any earlier one for [negative]. Its [answer] only counts if it
     * is still the last one then. Closing the photo or the darkroom right away doesn't stop this.
     * Both are called on the main thread, so [request] has to leave it for anything slow.
     */
    fun <T> ask(negative: Negative, request: suspend () -> T, answer: (T) -> Unit) {
        val id = Any()
        requests[negative] = id
        scope.launch {
            withContext(NonCancellable) {
                val given = request()
                if (requests.remove(negative, id)) answer(given)
            }
        }
    }

    /** Has the last request for [negative] end unnoticed. */
    fun forget(negative: Negative) {
        requests -= negative
    }
}

/** What every [OpenSession] of a darkroom works with. */
internal class EditorTools(
    val scope: CoroutineScope,
    val desk: QueueDesk,
    val tasks: TaskLedger,
    val requests: LastRequests,
    val inspector: GrainInspector,
    val renderer: EditorRenderer,
    val render: RenderScan,
    /** Whether Gallery has a JPEG. Throws an exception if it can't tell. */
    val isPublished: (ByteArray) -> Boolean,
    /** Has the darkroom reopen a photo with a recipe after process death. */
    val keepOpen: (Negative, Recipe) -> Unit,
)

/** What makes the [print] give way to something else: the original recipe if it is [withOriginal], or else Neutral. */
private class Comparison(val print: Frame, val withOriginal: Boolean)

/**
 * A photo from when it is opened until it is closed or makes way for another, with all that is only true of it
 * until then. [begin] once the darkroom has this, and drop it after [close].
 *
 * It opens with [recipe], and with the [scan] that has been read already, if any. While [paused], it doesn't
 * render. Call everything on the main thread.
 */
internal class OpenSession(
    private val tools: EditorTools,
    val negative: Negative,
    recipe: Recipe,
    scan: Scan.Ready?,
    private var paused: Boolean,
) {
    var frame by mutableStateOf(Frame(negative, recipe, Scan.Developing(), scan))
        private set

    private var comparison by mutableStateOf<Comparison?>(null)

    /** What to go back to while the [frame] shows something else for comparison. */
    private val print: Frame? get() = comparison?.print

    /** The recipe of the print that the [frame] is compared with, or null outside a comparison. */
    val compared: Recipe? get() = print?.recipe
    val comparing: Boolean get() = comparison != null

    /** See [DarkroomModel.showingOriginal]. */
    val showingOriginal: Boolean get() = comparison?.withOriginal == true

    /** See [DarkroomModel.originalRecipe]. */
    var originalRecipe by mutableStateOf<Recipe?>(null)
        private set

    /** See [DarkroomModel.replacement]. */
    var replacement by mutableStateOf<Recipe?>(null)
        private set

    /** See [DarkroomModel.unremembered]. */
    var unremembered by mutableStateOf<Notice?>(null)
        private set

    /** The neutral scan of the photo, once there is one. With it, comparing again is instant. */
    private var neutral: Scan.Ready? = null

    /** The films that this photo came out as before, for when the user goes back to one. */
    private val recent = RecentScans()

    /**
     * The recipe that the queue has said it has for the photo, see [Recipe.queued]. Null as long as an answer is on
     * its way, so that a request never counts on another one that can still fail.
     */
    private var confirmed: Recipe? = null

    private var development: Job? = null

    /** Looks for the [checkedScan] in Gallery. */
    private var savedCheck: Job? = null
    private var checkedScan: Scan.Ready? = null
    private var closed = false

    fun begin() {
        tools.keepOpen(negative, frame.recipe)
        findOriginalRecipe()
        show(frame.recipe, frame.finished)
    }

    /** It never changes, so once it is there that is all. A later attempt that fails mustn't take it back. */
    private fun findOriginalRecipe() {
        if (originalRecipe != null || closed) return
        tools.scope.launch {
            val found = tools.desk.firstRecipeOf(negative.file)
            if (!closed && found != null && originalRecipe == null) originalRecipe = found
        }
    }

    /** What the queue was asked goes on, as the roll has to say if that loses the grain. */
    fun close() {
        closed = true
        development?.cancel()
        savedCheck?.cancel()
        recent.clear()
    }

    /** Gives up what only saves a render later. What is on screen stays. */
    fun trimMemory() = recent.clear()

    /** Stops rendering, or carries on. The user may have made room on the phone or changed the album in Gallery. */
    fun setPaused(paused: Boolean) {
        this.paused = paused
        if (paused) {
            stopRender()
            return
        }
        findOriginalRecipe()
        settleRender()
        val scan = (frame.scan as? Scan.Ready)?.takeUnless { comparing } ?: return
        if (unremembered != null) remember(scan)
        checkSaved(scan)
    }

    /**
     * What a [change] makes of the current recipe, to [switchTo]. The screen may not have caught up with the last
     * change yet. During a comparison it is the print's recipe, not the one it is compared with. Returns null
     * if the look couldn't be picked again: then the change only becomes the [replacement].
     */
    fun propose(change: (Recipe) -> Recipe): Recipe? {
        val current = (print ?: frame).recipe
        val next = change(current)
        if (current.look.offered || next.look == current.look) return next
        replacement = next.takeIf { hasOriginal() }
        return null
    }

    /** Ends the [replacement], and returns it to [switchTo] unless the original has gone missing since. */
    fun takeReplacement(): Recipe? {
        val next = replacement ?: return null
        replacement = null
        return next.takeIf { hasOriginal() }
    }

    fun cancelReplacement() {
        replacement = null
    }

    /**
     * Whether the original is still there, and says so if it isn't. Then the last scan is all that is left, and
     * has to stay. Looks at the file, as the queue only notices on a restart.
     */
    private fun hasOriginal(): Boolean {
        if (negative.file.isFile) return true
        if (!tools.tasks.isBusy(negative)) tools.tasks.refuse(ORIGINAL_UNAVAILABLE)
        return false
    }

    /** Changes the recipe. That ends a comparison, without rendering the print again if it is about to change. */
    fun switchTo(next: Recipe) {
        val base = (print ?: frame).recipe
        // Even if a comparison already shows it smooth.
        if (base.grain && next == base.smooth) dropGrain()
        when {
            comparing && next == frame.recipe -> keepCompared()
            comparing && next == base -> endComparison()
            else -> develop(next)
        }
    }

    /**
     * Has the photo come out with [recipe]. Asking again for what is already there or on its way changes nothing.
     * Another recipe ends a comparison, but trying its failed render again doesn't.
     */
    fun develop(recipe: Recipe) {
        // During a comparison, the last scan of the print rather than what is on screen.
        val finished = print?.finished ?: frame.finished
        if (frame.recipe != recipe) {
            comparison = null
        } else if (frame.scan !is Scan.Failed) {
            return
        }
        if (!comparing) tools.keepOpen(negative, recipe)
        tools.tasks.dismissNotice()
        show(recipe, finished)
    }

    /**
     * Has the photo open without grain from now on, even if it last came out with another look. Doesn't wait
     * until the smooth scan is there, as the photo or the app may be closed before that.
     */
    private fun dropGrain() {
        confirmed = null
        tools.requests.ask(negative, { tools.desk.dropGrain(negative.file) }) { dropped ->
            if (!closed) unremembered = if (dropped) null else lookNotKept()
        }
    }

    /**
     * Looks closer at the photo or goes back to the whole frame, see [DarkroomModel.inspect]. Whatever is on screen
     * stays to find the way by.
     */
    fun inspect(mode: InspectionMode, fx: Float, fy: Float) {
        val before = frame.shown
        val back = print?.takeIf { mode != InspectionMode.Frame }
        if (back != null) {
            tools.tasks.dismissNotice()
            comparison = null
            // If the film was never finished, what it was compared with will do, unless another kit has cropped it.
            bring(back.recipe, back.finished ?: before?.takeIf { it.recipe.kit == back.recipe.kit })
        }
        val scan = before?.takeIf { it.recipe.kit == frame.recipe.kit } ?: frame.shown
        tools.inspector.open(mode, scan, fx, fy)
        settleRender()
    }

    /**
     * Ends a comparison on what is on screen for it. The render of that carries on, unless it failed and has to
     * start over.
     */
    private fun keepCompared() {
        tools.tasks.dismissNotice()
        comparison = null
        tools.keepOpen(negative, frame.recipe)
        when (val scan = frame.scan) {
            is Scan.Ready -> {
                remember(scan)
                checkSaved(scan)
            }
            is Scan.Failed -> show(frame.recipe, frame.finished)
            is Scan.Developing -> Unit // Remembered once it is ready.
        }
    }

    /** See [DarkroomModel.compare]. */
    fun compare() = compareWith((print ?: frame).recipe.neutral, original = false)

    /** See [DarkroomModel.compareOriginal]. */
    fun compareOriginal() {
        compareWith(originalRecipe ?: return, original = true)
    }

    /** Shows [other] in place of the print, or goes back if this comparison is on already or [other] no different. */
    private fun compareWith(other: Recipe, original: Boolean) {
        val back = print ?: frame
        if (other == back.recipe || comparison?.withOriginal == original) return endComparison()
        tools.tasks.dismissNotice()
        tools.inspector.close() // It has a comparison of its own.
        comparison = Comparison(back, original)
        // An original can be the very Neutral that is there from the other comparison, or on its way.
        if (other != frame.recipe) show(other, back.finished)
    }

    /** Goes back to the print, unless it is on screen anyway. */
    fun endComparison() {
        val back = print ?: return
        tools.tasks.dismissNotice()
        comparison = null
        show(back.recipe, back.finished)
    }

    /** Changes what is on screen, and lets the inspector catch up. */
    private fun place(recipe: Recipe, scan: Scan, finished: Scan.Ready?) {
        frame = Frame(negative, recipe, scan, finished)
        tools.inspector.update()
    }

    /** Puts [recipe] on screen, from a scan that is still around, here or in the queue, or else from a new render. */
    private fun show(recipe: Recipe, finished: Scan.Ready?) {
        bring(recipe, finished)
        settleRender()
    }

    /** Puts [recipe] on screen like [show], but leaves a render to the next [settleRender]. */
    private fun bring(recipe: Recipe, finished: Scan.Ready?) {
        development?.cancel()
        replacement = null // It was meant for what was there until now.
        val ready = listOfNotNull(finished, neutral).find { it.recipe == recipe }
        if (ready != null) {
            finish(ready)
        } else {
            place(recipe, Scan.Developing(), finished)
        }
    }

    /**
     * Has the [frame] finish if it is developing, unless it already does. While this is [paused] or the inspector goes
     * first, it stops instead, and keeps its recipe for when this is called again.
     */
    private fun settleRender() {
        if (paused || tools.inspector.open && frame.yieldsToInspector) {
            stopRender()
        } else if (development?.isActive != true) {
            startRender()
        }
    }

    /** The render has to start over after that, and so does its progress. */
    private fun stopRender() {
        development?.cancel()
        if (frame.scan is Scan.Developing) frame = Frame(negative, frame.recipe, Scan.Developing(), frame.finished)
    }

    /** Finishes the [frame] if it is developing, unless something else takes its place. */
    private fun startRender() {
        val developing = frame.scan as? Scan.Developing ?: return
        val recipe = frame.recipe
        val finished = frame.finished
        val known = recent[recipe] // Now, as [recent] belongs to this thread.
        development = tools.scope.launch {
            val rendered = tools.renderer.render(
                negative.file,
                // From the render's thread to this one. What arrives late is of a scan that nobody looks at.
                report = { done, total -> launch { developing.progress = RenderProgressState(done, total) } },
                ready = { known?.let { decodeScan(recipe, it) } ?: tools.desk.cachedScan(negative.file, recipe) },
                make = { original, pace ->
                    tools.render(original, recipe, pace::checkActive, pace.threads, pace::onProgress)
                },
            )
            when (rendered) {
                is Rendered.Finished -> finish(rendered.result)
                is RenderFailure ->
                    place(recipe, Scan.Failed(rendered.reason, rendered is RenderFailure.MissingOriginal), finished)
            }
        }
    }

    /** Shows [scan]. Unless it is only for comparison, the photo opens with its recipe from now on. */
    private fun finish(scan: Scan.Ready) {
        // The last one makes way. If it is the neutral one, it stays in any case.
        frame.finished?.takeIf { it !== scan && it.recipe.film }?.let { recent.keep(it.recipe, it.jpeg) }
        place(scan.recipe, scan, scan)
        if (!scan.recipe.film) neutral = scan
        if (!comparing) {
            remember(scan)
            checkSaved(scan)
        }
    }

    /**
     * Has the queue keep the recipe of [scan] and the scan itself, unless that was already done. Without
     * the scan, the queue develops the photo with that recipe, but not if it has crystals. So a loss of grain
     * is always reported, while the scan can still be saved to Gallery if the photo is open.
     */
    private fun remember(scan: Scan.Ready) {
        val queued = scan.recipe.queued
        val known = queued == confirmed
        confirmed = null
        tools.requests.ask(
            negative,
            { tools.desk.keep(negative.file, scan.recipe, scan.jpeg, lookIsKnown = known) },
        ) { kept ->
            val grainLost = when (kept) {
                Kept.Scan -> false
                Kept.Look -> scan.recipe.grain && !queued.grain
                Kept.Nothing -> scan.recipe.grain
            }
            if (!closed) {
                confirmed = queued.takeIf { kept != Kept.Nothing }
                unremembered = when {
                    grainLost -> grainNotKept()
                    kept == Kept.Nothing -> lookNotKept()
                    else -> null // The queue can make such a scan again.
                }
            } else if (grainLost) {
                tools.tasks.reportTrouble(
                    "The grain of ${negative.label} couldn't be kept. Check free storage before you develop it again.",
                    about = negative,
                )
            }
        }
    }

    /** Finds out whether Gallery has [scan], as it may have been saved earlier, or deleted there since. */
    private fun checkSaved(scan: Scan.Ready) {
        savedCheck?.cancel()
        checkedScan = scan
        savedCheck = tools.scope.launch {
            val there = withContext(Dispatchers.IO) {
                try {
                    tools.isPublished(scan.jpeg)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null // Saving it looks again, and then says so.
                }
            }
            if (there != null) scan.saved = there
        }
    }

    /** For when a save has found out more about [scan] than a check that began before it was over. */
    fun dropCheck(scan: Scan.Ready) {
        if (checkedScan === scan) savedCheck?.cancel()
    }
}

private fun lookNotKept() =
    Notice("clicada couldn't remember the look of this photo. Check free storage.", failed = true)

private fun grainNotKept() = Notice(
    "clicada couldn't keep this photo with its grain. Save the JPEG before you close it, or free up storage and come back.",
    failed = true,
)
