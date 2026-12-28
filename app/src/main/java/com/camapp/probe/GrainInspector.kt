package com.camapp.probe

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.SavedStateHandle
import com.camapp.probe.render.Look
import com.camapp.probe.render.Region
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TARGET = "loupe"

/** The engine refuses crystals in a smaller photo. engine/src/film.rs has the same number. */
private const val MIN_GRAIN_SIDE = 1000

/** Enough to go back and forth between a film and Neutral. */
private const val KEPT_FIELDS = 2

/** The pixels of a [region] made with [recipe], as they are before JPEG compression. */
internal class Field(val recipe: Recipe, val region: Region, val label: String, val image: ImageBitmap)

/**
 * What the microscope shows. [field] is the last one that was ready. Unless [outcome] is
 * [Outcome.Ready], that may be of another place or recipe than the one asked for.
 */
internal class Inspection(
    val loupe: Loupe,
    val recipe: Recipe,
    /** Whether there is a film that can be compared with Neutral. */
    val comparable: Boolean,
    val comparing: Boolean,
    /** The whole scan, to show where the [loupe] is. */
    val overview: ImageBitmap,
    val field: Field?,
    val outcome: Outcome,
) {
    sealed interface Outcome {
        data object Waiting : Outcome
        data object Ready : Outcome

        /** Without [canRetry], the same would only fail again. */
        class Failed(val title: String, val reason: String, val canRetry: Boolean) : Outcome
    }

    val label: String get() = fieldLabel(loupe.mode, comparing)
}

private fun fieldLabel(mode: InspectionMode, comparing: Boolean) = when {
    comparing -> "Neutral render"
    mode == InspectionMode.Grain -> "Simulated grain"
    else -> "Detail"
}

/**
 * The microscope of the darkroom. It takes a part of the open [frame] through the engine again, on the
 * same [lane] as every other render and one request at a time. A new request drops the last one. The
 * original is borrowed from the [desk] meanwhile, so that a deletion waits.
 *
 * Its place outlives the process in [saved]. Call everything on the main thread, which is also where
 * [scope] has to be.
 */
internal class GrainInspector(
    private val saved: SavedStateHandle,
    private val scope: CoroutineScope,
    private val lane: CoroutineDispatcher,
    private val desk: QueueDesk,
    private val render: RenderPart,
    private val frame: () -> Frame?,
) {
    /**
     * Null while the whole frame is on screen. That is also so until a reopened photo is there, and while
     * the photo itself can't be developed: the frame says why, and developing it again leads back here.
     */
    var view by mutableStateOf<Inspection?>(null)
        private set

    private var target = saved.get<String>(TARGET)?.let { LoupeTarget.parse(it) }
    private var comparing = false
    private var job: Job? = null
    private var onHold = false

    /** The last fields of this photo, newest first. */
    private var fields = emptyList<Field>()

    /**
     * Looks closer at the photo, or goes back to the whole frame. Between the closer modes the place stays
     * the same. Otherwise it is [fx] across and [fy] down, from 0 to 1, on the [scan] that was on screen.
     */
    fun open(mode: InspectionMode, scan: Scan.Ready?, fx: Float, fy: Float) {
        if (mode == InspectionMode.Frame) return close()
        if (scan == null || target?.mode == mode) return
        aim(target?.copy(mode = mode) ?: Loupe.at(mode, scan.width, scan.height, fx, fy).target)
    }

    fun step(direction: Direction) = move { it.step(direction) }

    /** Moves to a point of the overview, given from 0 to 1 across and down. */
    fun moveTo(fx: Float, fy: Float) = move { it.at(fx, fy) }

    /** Shows the same place of the film as Neutral, or goes back. */
    fun compare() {
        if (view?.comparable != true) return
        comparing = !comparing
        update()
    }

    /** Stops rendering, or carries on with what is still on its way. */
    fun setPaused(paused: Boolean) {
        onHold = paused
        if (paused) job?.cancel() else if (view?.outcome == Inspection.Outcome.Waiting) update()
    }

    /** Asks again for what is on screen or on its way. */
    fun retry() = update()

    /** Goes back to the whole frame, and forgets the place and everything rendered. */
    fun close() {
        job?.cancel()
        saved.remove<String>(TARGET)
        target = null
        comparing = false
        fields = emptyList()
        view = null
    }

    private fun move(change: (Loupe) -> Loupe) {
        val loupe = view?.loupe ?: return
        val next = change(loupe)
        // Dragging along an edge doesn't start the same render over and over.
        if (next.region != loupe.region) aim(next.target)
    }

    private fun aim(next: LoupeTarget) {
        target = next
        saved[TARGET] = next.format()
        update()
    }

    /** Catches up with the [frame]. Call it whenever that has changed. */
    fun update() {
        job?.cancel()
        val target = target
        val frame = frame()
        val shown = frame?.shown
        if (target == null || frame == null || shown == null) {
            view = null
            return
        }
        val mode = target.mode
        val loupe = Loupe(target, shown.width, shown.height)
        val film = with(frame.recipe) { Recipe.of(look, grain || mode == InspectionMode.Grain, adjustments) }
        val neutral = comparing && film.film
        val recipe = if (neutral) Recipe(Look.Neutral) else film
        fun show(outcome: Inspection.Outcome) {
            view = Inspection(loupe, recipe, film.film, neutral, shown.preview, fields.firstOrNull(), outcome)
        }

        val grainless = if (mode == InspectionMode.Grain) whyWithoutGrain(film, loupe) else null
        val known = fields.find { it.recipe == recipe && it.region == loupe.region }
        if (grainless != null) {
            show(unavailable(mode, grainless))
        } else if (known != null) {
            fields = listOf(known) + (fields - known)
            show(Inspection.Outcome.Ready)
        } else {
            show(Inspection.Outcome.Waiting)
            // Until the photo itself is developed, the lane is taken. Then this is called again, as it is
            // after a pause.
            if (onHold || frame.scan == Scan.Developing) return
            job = scope.launch {
                desk.checkResources()
                val outcome = try {
                    val image = develop(frame.negative.file, recipe, loupe.region)
                    ensureActive()
                    if (image == null) {
                        unavailable(mode, "The original is no longer on this phone.")
                    } else {
                        val field = Field(recipe, loupe.region, fieldLabel(mode, neutral), image)
                        fields = (listOf(field) + fields).take(KEPT_FIELDS)
                        Inspection.Outcome.Ready
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IllegalArgumentException) { // The engine words these for people.
                    unavailable(mode, e.message ?: "It can't be developed like this any more.")
                } catch (e: TooWarmException) {
                    failed(e.reason)
                } catch (_: Exception) {
                    failed("The file couldn't be read.")
                } catch (_: OutOfMemoryError) {
                    failed("There isn't enough free memory. Close other apps and try again.")
                }
                // A render that fails after being cancelled throws its own error, not a cancellation.
                ensureActive()
                show(outcome)
            }
        }
    }

    /** Returns null if the original is gone. */
    private suspend fun develop(original: File, recipe: Recipe, region: Region): ImageBitmap? = withContext(lane) {
        desk.withOriginal(original) {
            val pace = EditorPace(desk.resources, ensureActive = { ensureActive() })
            render(it, recipe, region, pace::checkActive, pace.threads, pace::onProgress).asImageBitmap()
        }
    }
}

/** Null if [recipe] can have crystals on the scan of [loupe]. */
private fun whyWithoutGrain(recipe: Recipe, loupe: Loupe): String? = when {
    !recipe.film -> "${recipe.label} isn't film. Choose a film to see its grain."
    maxOf(loupe.scanWidth, loupe.scanHeight) < MIN_GRAIN_SIDE ->
        "It is ${loupe.scanWidth} × ${loupe.scanHeight} pixels. Film grain needs $MIN_GRAIN_SIDE on the long side."
    else -> null
}

private fun unavailable(mode: InspectionMode, reason: String) =
    Inspection.Outcome.Failed("${mode.name} view isn't available for this photo.", reason, canRetry = false)

private fun failed(reason: String) =
    Inspection.Outcome.Failed("Couldn't show this part of the photo.", reason, canRetry = true)
