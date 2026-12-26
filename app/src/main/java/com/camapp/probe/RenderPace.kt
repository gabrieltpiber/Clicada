package com.camapp.probe

import com.camapp.probe.render.NeutralRenderer
import com.camapp.probe.resources.Heat
import com.camapp.probe.resources.ResourceState
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/** What a photo develops on while the phone is cool: the fast cores of the Galaxy S23, where grain was measured. */
internal const val COOL_THREADS = 5

/** What it develops on once the phone is warm. */
internal const val WARM_THREADS = NeutralRenderer.DEFAULT_THREADS

/** Long enough to let the cores idle, and too short to be noticed when a render is stopped. */
private const val REST_MILLIS = 25L

/** How many threads a render should begin with. Whether it may begin at all is another matter. */
internal val ResourceState.renderThreads: Int get() = if (heat == Heat.Normal) COOL_THREADS else WARM_THREADS

/** The same for the queue, which also leaves cores for the camera while that is open. */
internal fun ResourceState.queueThreads(cameraOpen: Boolean): Int = if (cameraOpen) WARM_THREADS else renderThreads

/** The phone has to cool before it develops anything else. */
internal class TooWarmException : Exception("The phone is too warm.") {
    /** For the user. */
    val reason = "Your phone is too warm to keep developing. Wait for it to cool and try again."
}

/** How many bands of a render are [done], of the [total] that there are. */
internal data class RenderProgressState(val done: Int, val total: Int) {
    /** From 0 to 1. */
    val fraction: Float get() = done.toFloat() / total
    val percent: Int get() = done * 100 / total
}

/**
 * How a single render of an open photo goes easy on the [phone]. Make one right before the render and on
 * its thread. That throws a [TooWarmException] if the phone is too warm to begin, and [checkActive] does
 * if it gets too warm later.
 *
 * [ensureActive] throws once nobody wants the render any more. [report] hears of each band. [sleep] is
 * for so many milliseconds.
 */
internal class EditorPace(
    private val phone: StateFlow<ResourceState>,
    private val ensureActive: () -> Unit,
    private val report: (done: Int, total: Int) -> Unit = { _, _ -> },
    private val sleep: (Long) -> Unit = Thread::sleep,
) {
    /** Stays the same for the whole render. */
    val threads = phone.value.renderThreads

    init {
        checkActive()
    }

    fun checkActive() {
        ensureActive() // First, as the heat doesn't matter to a render that nobody wants.
        if (phone.value.heat >= Heat.DevelopmentHeld) throw TooWarmException()
    }

    fun onProgress(done: Int, total: Int) {
        report(done, total)
        phone.restBetweenBands(done, total, sleep)
    }
}

/**
 * Has the thread of a render rest after each band but the last while the phone is warm. An interruption
 * only ends the rest. Whether the render goes on is up to its next check.
 */
internal fun StateFlow<ResourceState>.restBetweenBands(
    done: Int,
    total: Int,
    sleep: (Long) -> Unit = Thread::sleep,
) {
    if (done >= total || !value.shouldYield) return
    try {
        sleep(REST_MILLIS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    }
}

/** What became of a render that somebody still waits for. */
internal sealed interface Rendered<out T> {
    class Finished<T>(val result: T) : Rendered<T>
}

/** Why there is nothing to show, with a [reason] for the user. */
internal sealed class RenderFailure(val reason: String) : Rendered<Nothing> {
    /** The photo can't be made like that, so the same would only fail again. */
    class Unavailable(reason: String) : RenderFailure(reason)

    /** Another try may go better. */
    class Retryable(reason: String) : RenderFailure(reason)

    class MissingOriginal : RenderFailure("The original is no longer on this phone.")
}

private fun unreadable() = RenderFailure.Retryable("The file couldn't be read.")

/**
 * Makes what the user looks at, whole or in part, on the [lane] that all renders share. It goes easy on the
 * phone, see [EditorPace], and borrows the original from the [desk], so that a deletion waits.
 *
 * Call it on the main thread. Only the work itself is done on the [lane].
 */
internal class EditorRenderer(private val desk: QueueDesk, private val lane: CoroutineDispatcher) {
    /**
     * Returns what is [ready], or else what [make] makes of the [original], or why there is neither. Once this is
     * cancelled, it returns nothing. [ready] and [make] are called on the [lane], and [report] hears of each band
     * of [make] on the thread that renders it, so it must not touch what belongs to the main thread.
     *
     * By the time this returns, the original has been given back and the [lane] is free for other renders.
     */
    suspend fun <T : Any> render(
        original: File,
        report: (done: Int, total: Int) -> Unit = { _, _ -> },
        ready: suspend () -> T? = { null },
        make: (File, EditorPace) -> T,
    ): Rendered<T> {
        desk.checkResources()
        val rendered = withContext(lane) {
            attempt {
                ready() ?: desk.withOriginal(original) { file ->
                    make(file, EditorPace(desk.resources, { ensureActive() }, report))
                }
            }
        }
        // A render that fails after being cancelled throws its own error, not a cancellation. That ends here.
        currentCoroutineContext().ensureActive()
        return when (rendered) {
            is RenderFailure -> rendered
            is Rendered.Finished -> rendered.result?.let { Rendered.Finished(it) } ?: RenderFailure.MissingOriginal()
        }
    }

    private inline fun <T> attempt(work: () -> T): Rendered<T> = try {
        Rendered.Finished(work())
    } catch (e: CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) { // The engine words these for people.
        RenderFailure.Unavailable(e.message ?: "It can't be developed like this any more.")
    } catch (e: TooWarmException) {
        RenderFailure.Retryable(e.reason)
    } catch (_: Exception) {
        unreadable()
    } catch (_: OutOfMemoryError) {
        RenderFailure.Retryable("There isn't enough free memory. Close other apps and try again.")
    }
}
