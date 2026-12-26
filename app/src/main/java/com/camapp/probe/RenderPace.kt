package com.camapp.probe

import com.camapp.probe.render.NeutralRenderer
import com.camapp.probe.resources.Heat
import com.camapp.probe.resources.ResourceState
import kotlinx.coroutines.flow.StateFlow

/** What an open photo develops on: the fast cores of the Galaxy S23, where grain was measured. */
internal const val EDITOR_THREADS = 5

/** What it develops on once the phone is warm, which is also all that the queue ever takes. */
internal const val WARM_THREADS = NeutralRenderer.DEFAULT_THREADS

/** Long enough to let the cores idle, and too short to be noticed when a render is stopped. */
private const val REST_MILLIS = 25L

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
    val threads = if (phone.value.shouldYield) WARM_THREADS else EDITOR_THREADS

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
