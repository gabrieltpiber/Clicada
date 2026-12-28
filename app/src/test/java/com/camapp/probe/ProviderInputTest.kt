package com.camapp.probe

import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

private const val AWAIT_MILLIS = 10_000L

class ProviderInputTest {
    /** Longer than what is read ahead. */
    private val bytes = ByteArray(1_000_000) { (it * 7).toByte() }

    /** Calls [onRead] before each read, and knows whether it was closed. */
    private inner class Source(private val onRead: (reads: Int) -> Unit = {}) : InputStream() {
        private val content = bytes.inputStream()
        private var reads = 0
        val closed = CountDownLatch(1)

        override fun read(): Int = throw AssertionError("One byte at a time")
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            onRead(++reads)
            return content.read(buffer, offset, length)
        }
        override fun close() = closed.countDown()

        fun awaitClose() = assertTrue(closed.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS))
    }

    @Test fun passesOnEveryByteAndClosesTheSource() {
        val source = Source()
        assertArrayEquals(bytes, ProviderInput(AWAIT_MILLIS) { source }.use { it.readBytes() })
        source.awaitClose()

        val single = ProviderInput(AWAIT_MILLIS) { byteArrayOf(1, -1).inputStream() }
        assertEquals(listOf(1, 255, -1, -1), single.use { List(4) { _ -> it.read() } })
    }

    @Test fun passesOnWhatGoesWrong() {
        val unplugged = IOException("unplugged")
        val failure = assertThrows(IOException::class.java) {
            ProviderInput(AWAIT_MILLIS) { Source { if (it == 3) throw unplugged } }.use { it.readBytes() }
        }
        assertSame(unplugged, failure)
        assertThrows(SecurityException::class.java) {
            ProviderInput(AWAIT_MILLIS) { throw SecurityException("No access") }.use { it.read() }
        }
        assertThrows(FileNotFoundException::class.java) { ProviderInput(AWAIT_MILLIS) { null }.use { it.read() } }
    }

    @Test fun givesUpOnASourceThatStopsAndClosesIt() {
        val never = CountDownLatch(1)
        val source = Source { if (it == 3) never.await() }
        assertThrows(StalledException::class.java) { ProviderInput(100) { source }.use { it.readBytes() } }
        source.awaitClose()
    }

    /** Some don't even care that their thread is interrupted. */
    @Test fun givesUpOnASourceThatNeverOpensAndClosesItIfItDoesAfterAll() {
        val answer = CountDownLatch(1)
        val source = Source { throw AssertionError("Read for nobody") }
        assertThrows(StalledException::class.java) {
            ProviderInput(100) {
                while (answer.count > 0) runCatching { answer.await() }
                source
            }.use { it.read() }
        }
        assertEquals(1, source.closed.count)
        answer.countDown()
        source.awaitClose()
    }

    /** Only the source has to hurry, not whoever reads from this. */
    @Test fun aSlowReaderIsNoStall() {
        val slow = ProviderInput(300) { Source() }.use { input ->
            val head = ByteArray(10).also { assertEquals(10, input.read(it)) }
            Thread.sleep(600)
            head + input.readBytes()
        }
        assertArrayEquals(bytes, slow)
    }

    /** Each byte comes in time, but the file never would. */
    @Test fun givesUpOnASourceThatOnlyTrickles() {
        val closed = CountDownLatch(1)
        val trickle = object : InputStream() {
            override fun read(): Int = throw AssertionError("One byte at a time")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = 1.also { Thread.sleep(10) }
            override fun close() = closed.countDown()
        }
        val failure = assertThrows(StalledException::class.java) {
            ProviderInput(AWAIT_MILLIS, limitMillis = 300) { trickle }.use { it.readBytes() }
        }
        assertTrue(failure.message, "too long" in failure.message.orEmpty())
        assertTrue(closed.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS))
    }

    @Test fun aCancelledReaderStopsWaitingAndClosesTheSource() = runBlocking {
        val waiting = CountDownLatch(1)
        val never = CountDownLatch(1)
        val source = Source {
            if (it == 3) {
                waiting.countDown()
                never.await()
            }
        }
        var failure: Throwable? = null
        val reading = async(Dispatchers.Default) {
            ProviderInput(100 * AWAIT_MILLIS) { source }.lend(Dispatchers.IO) { input ->
                runCatching { input.readBytes() }.onFailure { failure = it }.getOrThrow()
            }
        }
        assertTrue(waiting.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS))
        withTimeout(AWAIT_MILLIS) { reading.cancelAndJoin() }
        assertTrue("$failure", failure is IOException) // So whoever reads cleans up as after any other failure.
        assertTrue(runCatching { reading.await() }.exceptionOrNull() is CancellationException)
        source.awaitClose()
    }

    @Test fun aReaderThatIsAlreadyCancelledNeverBegins() = runBlocking {
        var began = false
        val reading = launch {
            cancel()
            ProviderInput(AWAIT_MILLIS) { throw AssertionError("Opened") }.lend(Dispatchers.IO) { began = true }
        }
        reading.join()
        assertTrue(reading.isCancelled)
        assertFalse(began)
    }

    /** Or an original could be there without a place on the roll. */
    @Test fun whatIsDoneWithTheWholeFileIsNotCancelled() = runBlocking {
        val read = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        var finished = false
        val reading = async(Dispatchers.Default) {
            ProviderInput(AWAIT_MILLIS) { Source() }.lend(Dispatchers.IO) { input ->
                assertArrayEquals(bytes, input.readBytes())
                read.countDown()
                cancelled.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS)
                withTimeout(AWAIT_MILLIS) { finished = true }
            }
        }
        assertTrue(read.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS))
        reading.cancel()
        cancelled.countDown()
        withTimeout(AWAIT_MILLIS) { reading.join() }
        assertTrue(finished)
    }

    @Test fun lendsEveryByteAndClosesTheSource() = runBlocking {
        val source = Source()
        assertArrayEquals(bytes, ProviderInput(AWAIT_MILLIS) { source }.lend(Dispatchers.IO) { it.readBytes() })
        source.awaitClose()
    }

    @Test fun opensNothingUntilItIsRead() =
        ProviderInput(AWAIT_MILLIS) { throw AssertionError("Opened") }.close()
}
