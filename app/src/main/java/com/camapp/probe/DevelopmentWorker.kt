package com.camapp.probe

import android.database.sqlite.SQLiteException
import com.camapp.probe.queue.DevelopmentOutcome
import com.camapp.probe.queue.FrameQueue
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.queue.Stage
import com.camapp.probe.resources.Heat
import com.camapp.probe.resources.ResourceGate
import com.camapp.probe.resources.ResourceState
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** After memory ran low on this many renders, with none finished in between, the next one waits for the user. */
private const val MAX_MEMORY_STOPS = 3

/** Why the whole queue has stopped. What is wrong with a single frame is in [QueueFrame.failure]. */
internal enum class QueueProblem(val text: String) {
    /** Lasts until [DevelopmentWorker.retry], as each render would only fill the memory again. */
    Memory("There isn't enough free memory. Close other apps and try again."),

    /** The worker also tries again by itself. */
    Storage("Clicada couldn't read or update its photos. Check free storage and try again."),
}

/** What keeps the worker from developing. The queue itself looks after the user's pause. */
private enum class Obstacle { Editor, Hidden, Heat, LowMemory }

/** Low memory comes last, so it only gets the blame if nothing else is in the way. */
private fun obstacle(phone: ResourceState, editing: Boolean): Obstacle? = when {
    editing -> Obstacle.Editor
    phone.canDevelop -> null
    !phone.visible -> Obstacle.Hidden
    phone.heat >= Heat.DevelopmentHeld -> Obstacle.Heat
    else -> Obstacle.LowMemory
}

/**
 * Develops the [queue] while the [gate] allows it and no photo is open in the editor. Anything that
 * gets in the way stops the render, and its frame is the first to be developed afterwards.
 *
 * [render] is called on a background thread, for one frame at a time, with the threads to take for all of it:
 * fewer on a warm phone, or while [cameraOpen]. It should notice soon when it is cancelled, and must not throw a
 * CancellationException otherwise, or the frame starts over.
 */
internal class DevelopmentWorker(
    private val queue: FrameQueue,
    private val gate: ResourceGate,
    private val editorOpen: StateFlow<Boolean>,
    private val cameraOpen: StateFlow<Boolean>,
    private val storageRetryMillis: Long = 30_000,
    private val render: suspend (QueueFrame, threads: Int) -> ByteArray,
) {
    private val published = MutableStateFlow<QueueProblem?>(null)

    /** Stays until the next scan is finished or the user asks to [retry]. */
    val problem: StateFlow<QueueProblem?> = published.asStateFlow()

    /** Tries again after a [problem]. To retry a frame that failed, use [FrameQueue.develop]. */
    fun retry() {
        published.value = null
    }

    /** Works until it is cancelled. Call it once, on the main thread, as the [gate] belongs there. */
    suspend fun run(): Nothing {
        var memoryStops = 0
        while (true) {
            // The queue keeps the errors of a render with their frame, so these are its own. Anything
            // but a storage error is a bug, and has to surface.
            val outcome = try {
                awaitWork()
                if (gate.refresh().canDevelop) developNext() else DevelopmentOutcome.Idle
            } catch (_: IOException) {
                null
            } catch (_: SQLiteException) {
                null
            }
            when (outcome) {
                null -> {
                    published.value = QueueProblem.Storage
                    withTimeoutOrNull(storageRetryMillis) { awaitRetry() }
                }
                DevelopmentOutcome.Developed -> {
                    memoryStops = 0
                    published.value = null
                }
                DevelopmentOutcome.OutOfMemory -> {
                    memoryStops++
                    if (memoryStops >= MAX_MEMORY_STOPS) {
                        memoryStops = 0
                        published.value = QueueProblem.Memory
                        awaitRetry()
                    }
                }
                // None of these shows that there is enough memory or storage again.
                DevelopmentOutcome.Failed, DevelopmentOutcome.Stopped, DevelopmentOutcome.Idle -> {}
            }
        }
    }

    /** Only watches the strip between frames, so the changes that a render makes to it can't stop it. */
    private suspend fun awaitWork() {
        combine(queue.frames, queue.paused, gate.state, editorOpen) { frames, paused, phone, editing ->
            !paused && obstacle(phone, editing) == null && frames.any { it.stage == Stage.Waiting }
        }.first { it }
    }

    private suspend fun awaitObstacle(): Obstacle =
        combine(gate.state, editorOpen) { phone, editing -> obstacle(phone, editing) }.filterNotNull().first()

    private suspend fun awaitRetry() {
        problem.first { it == null }
    }

    /**
     * Develops one frame, unless an [Obstacle] stops it. Being stopped by low memory counts as
     * [DevelopmentOutcome.OutOfMemory], just like a render that runs into the limit by itself.
     */
    private suspend fun developNext(): DevelopmentOutcome = coroutineScope {
        val development = async {
            queue.developNext { frame -> render(frame, gate.state.value.queueThreads(cameraOpen.value)) }
        }
        val watch = async { awaitObstacle() }
        val obstacle = select<Obstacle?> {
            development.onJoin { null } // First, as it wins if both are ready.
            watch.onAwait { it }
        }
        watch.cancel()
        if (obstacle != null) development.cancelAndJoin()
        when {
            !development.isCancelled -> development.await() // It may still have finished in time.
            obstacle == Obstacle.LowMemory -> DevelopmentOutcome.OutOfMemory
            else -> DevelopmentOutcome.Stopped
        }
    }
}
