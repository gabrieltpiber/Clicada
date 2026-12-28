package com.camapp.probe

import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val CHUNK_BYTES = 1 shl 16
private const val CHUNKS_AHEAD = 4
private const val LIMIT_MILLIS = 5 * 60_000L

/** Its message can be shown. */
internal class StalledException(message: String) : IOException(message)

/**
 * What [open] returns, for as long as the app behind it keeps going. That is code of others, and any call to it
 * can block forever. So only a thread of its own ever makes one, and once nothing has come from there for
 * [stallMillis], reading fails with a [StalledException]. So it does if the file isn't there [limitMillis] after
 * the first read, or an app that sends a byte now and then could hold up the reader for good.
 *
 * Closing this never waits either. It stops the thread and closes the source, or has the thread do so whenever
 * the app answers after all. Meant for a single reader, but any thread can close it, which ends a read that is
 * under way with an IOException.
 */
internal class ProviderInput(
    private val stallMillis: Long,
    private val limitMillis: Long = LIMIT_MILLIS,
    private val open: () -> InputStream?,
) : InputStream() {
    /** A piece of the file, or its end if there is no [size], or why there is no more of it. */
    private class Chunk(val bytes: ByteArray, val size: Int, val failure: Throwable? = null)

    private val arrived = ArrayBlockingQueue<Chunk>(CHUNKS_AHEAD)
    private var chunk = Chunk(ByteArray(0), 0)
    private var position = 0
    private var started = 0L
    @Volatile private var provider: Thread? = null
    @Volatile private var source: InputStream? = null

    /** Whether the [provider] is done with the [source], and has closed it or is about to. */
    @Volatile private var ended = false
    @Volatile private var closed = false

    override fun read(): Int {
        val single = ByteArray(1)
        return if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xFF
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position == chunk.size) {
            chunk = await()
            position = 0
        }
        chunk.failure?.let { throw it }
        if (chunk.size < 0) return -1
        val count = minOf(length, chunk.size - position)
        chunk.bytes.copyInto(buffer, offset, position, position + count)
        position += count
        return count
    }

    private fun await(): Chunk {
        if (closed) throw IOException("Closed.")
        if (provider == null) {
            started = System.nanoTime()
            provider = thread(isDaemon = true, name = "Clicada-Import") { fetch() }
            if (closed) provider?.interrupt() // Whoever closed this may have come too early to do that.
        }
        val left = limitMillis - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        if (left > 0) arrived.poll(minOf(stallMillis, left), TimeUnit.MILLISECONDS)?.let { return it }
        throw StalledException(
            if (left <= stallMillis) "The app that keeps the file took too long. Try again."
            else "The app that keeps the file stopped responding. Try again.",
        )
    }

    private fun fetch() {
        try {
            val input = open() ?: throw FileNotFoundException("There is no such file.")
            source = input
            input.use {
                while (!closed) {
                    val bytes = ByteArray(CHUNK_BYTES)
                    val size = it.read(bytes)
                    if (size < 0) ended = true
                    if (size != 0) hand(Chunk(bytes, size))
                    if (size < 0) return
                }
            }
        } catch (e: Throwable) {
            ended = true
            hand(Chunk(ByteArray(0), -1, e))
        }
    }

    /** Waits for the reader to catch up, unless it is gone. */
    private fun hand(chunk: Chunk) {
        try {
            while (!closed && !arrived.offer(chunk, 1, TimeUnit.SECONDS)) Unit
        } catch (_: InterruptedException) {
            // Only close does that.
        }
    }

    /**
     * Runs [action] on [dispatcher] and closes this afterwards. If the caller is cancelled, this is closed at
     * once, so that [action] doesn't go on waiting for the app. Otherwise [action] isn't cancelled: once it has
     * the whole file, it can finish what it does with that.
     */
    suspend fun <T> lend(dispatcher: CoroutineDispatcher, action: suspend (InputStream) -> T): T = coroutineScope {
        // At once, as a coroutine that is cancelled before it has begun would never close anything.
        val watch = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                close()
            }
        }
        try {
            ensureActive() // Or it would still begin, although there is nothing to read any more.
            withContext(NonCancellable + dispatcher) { action(this@ProviderInput) }
        } catch (e: IOException) {
            ensureActive() // Or else it is only what closing this has led to.
            throw e
        } finally {
            watch.cancel()
        }
    }

    override fun close() {
        synchronized(arrived) {
            if (closed) return
            closed = true
        }
        // Wakes the reader. What the thread may still add before it notices leaves enough room for this.
        arrived.clear()
        arrived.offer(Chunk(ByteArray(0), -1, IOException("Closed.")))
        if (ended) return
        provider?.interrupt()
        // Not even this is sure to return.
        source?.let { thread(isDaemon = true, name = "Clicada-Import-Close") { runCatching { it.close() } } }
    }
}
