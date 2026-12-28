package com.camapp.probe

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ActiveRendersTest {
    private val renders = ActiveRenders()
    private val any get() = renders.any.value

    @Test fun lastsAsLongAsTheRenderAndReturnsItsResult() {
        assertFalse(any)
        repeat(2) {
            assertEquals("A scan", renders.track { assertTrue(any); "A scan" })
            assertFalse(any)
        }
    }

    @Test fun endsHoweverTheRenderDoes() {
        for (error in listOf(IllegalArgumentException(), TooWarmException(), OutOfMemoryError())) {
            assertSame(error, runCatching { renders.track { throw error } }.exceptionOrNull())
            assertFalse("$error", any)
        }
        fun leaveEarly(): Unit = renders.track { return }
        leaveEarly()
        assertFalse(any)
    }

    @Test fun oneOfTwoIsEnough() {
        renders.track {
            runCatching { renders.track { throw IllegalStateException() } }
            assertTrue(any)
        }
        assertFalse(any)
    }

    @Test fun aSuspendedRenderCountsUntilItIsCancelled() = runBlocking {
        val first = launch(start = CoroutineStart.UNDISPATCHED) { renders.track { awaitCancellation() } }
        val end = CompletableDeferred<Unit>()
        val second = launch(start = CoroutineStart.UNDISPATCHED) { renders.track { end.await() } }
        first.cancelAndJoin()
        assertTrue(any)
        end.complete(Unit)
        second.join()
        assertFalse(any)
    }

    @Test fun losesNoneFromSeveralThreads() {
        val begin = CountDownLatch(1)
        renders.track {
            val threads = List(4) {
                thread {
                    begin.await()
                    repeat(10_000) { renders.track {} }
                }
            }
            begin.countDown()
            threads.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }
            assertTrue(threads.none { it.isAlive })
            assertTrue(any)
        }
        assertFalse(any)
    }
}
