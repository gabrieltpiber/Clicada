package com.camapp.probe

import com.camapp.probe.queue.FrameQueue
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val RETRY_MILLIS = 30_000L
private const val MAX_RETRIES = 10

/** More than that say nothing new, and would push everything else off the screen. */
private const val MAX_PROBLEMS = 10

/** What can go wrong with a photo between the shutter and the roll. */
internal enum class CaptureProblem(val text: String) {
    Lost("A photo was lost because the camera closed before it arrived. Take it again."),
    NotSaved("A photo couldn't be saved. Check free storage and take it again."),
    LookNotNoted(
        "clicada couldn't store a note of the look of your last photo. Check that it has the right one, and free up storage.",
    ),
}

/**
 * Puts finished originals on the roll of [queue], and tries again while storage is in the way. It
 * belongs to the process and knows no screen, as a photo can be finished after its screen is gone. For the same
 * reason, it keeps the [problems] of photos until the user has seen them.
 *
 * After [MAX_RETRIES] it waits for the next original or the next [retry]. The next launch finds
 * whatever is still left by then. Calls can come from any thread.
 */
internal class Intake(
    private val queue: FrameQueue,
    // One thread, so that photos join in the order they were taken.
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1)),
    private val retryMillis: Long = RETRY_MILLIS,
) {
    /** The originals that are [waiting], each with the recipe it came with. Changes only under the lock of this. */
    @Volatile private var left = emptyMap<File, String>()
    private val leftOriginals = MutableStateFlow(emptySet<File>())
    private var retrying: Job? = null

    /** The originals that are safe, but that storage has kept off the roll so far. */
    val waiting: StateFlow<Set<File>> = leftOriginals.asStateFlow()

    private val reported = MutableStateFlow(emptyList<CaptureProblem>())

    /**
     * What went wrong with photos since the last [dismissProblems], oldest first. The same problem is there once
     * for each photo that had it, but only the last [MAX_PROBLEMS] stay.
     */
    val problems: StateFlow<List<CaptureProblem>> = reported.asStateFlow()

    fun report(problem: CaptureProblem) = reported.update { (it + problem).takeLast(MAX_PROBLEMS) }

    fun dismissProblems() {
        reported.value = emptyList()
    }

    /** Like [enlist], but returns at once. */
    fun add(original: File, recipe: String) {
        scope.launch { enlist(original, recipe) }
    }

    /**
     * Gives a finished original its place in the queue, to be developed with [recipe]. If that returns
     * false, it is tried again later, still with the recipe that the original first came with.
     */
    suspend fun enlist(original: File, recipe: String): Boolean {
        val joined = join(original, recipe)
        retry(after = retryMillis)
        return joined
    }

    /** Has every original that is still [waiting] try again, in place of the retries that were planned. */
    fun retry(after: Long = 0) {
        synchronized(this) {
            retrying?.cancel()
            retrying = if (left.isEmpty()) null else scope.launch {
                delay(after)
                repeat(MAX_RETRIES) {
                    left.forEach { (original, recipe) -> join(original, recipe) }
                    if (left.isEmpty()) return@launch
                    delay(retryMillis)
                }
            }
        }
    }

    /** Also done with one that has been deleted in the meantime. */
    private suspend fun join(original: File, recipe: String): Boolean {
        val first = left[original] ?: recipe
        val joined = unlessStorageFails {
            queue.ensureRegistered(original, first)
            true
        } ?: false
        synchronized(this) {
            left = if (joined) left - original else left + (original to first)
            leftOriginals.value = left.keys
        }
        return joined
    }

    companion object {
        private var shared: Intake? = null

        /** The one that goes with the only queue of this app. */
        fun of(queue: FrameQueue): Intake = synchronized(this) {
            shared?.takeIf { it.queue === queue } ?: Intake(queue).also { shared = it }
        }
    }
}
