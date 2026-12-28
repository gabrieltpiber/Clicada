package com.camapp.probe.render

import com.camapp.probe.render.NeutralRenderer.MAX_BYTES
import com.camapp.probe.render.NeutralRenderer.MAX_PIXELS
import com.camapp.probe.render.NeutralRenderer.MAX_SIDE
import com.camapp.probe.render.NeutralRenderer.MAX_THREADS
import com.camapp.probe.render.NeutralRenderer.MIN_GRAIN_SIDE
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The app has numbers of its own for what the engine knows and takes. If one side changes alone, this fails.
 * What the engine can't be asked for, it gives away by what it refuses: each limit is tried from both sides.
 */
class EngineContractTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun bothKnowTheSameLooksAndTheirBalance() {
        for (look in Look.entries) assertEquals("$look", look.kelvin ?: 0, NeutralRenderer.balance(look.id))
        val next = Look.entries.maxOf { it.id } + 1
        for (id in listOf(next, -1, Int.MIN_VALUE, Int.MAX_VALUE)) {
            val refusal = assertThrows("$id", IllegalStateException::class.java) { NeutralRenderer.balance(id) }
            assertEquals("The engine doesn't know this look.", refusal.message)
        }
    }

    @Test fun bothTakeAsManyThreads() {
        assertEquals(NeutralRenderer.maxThreads(), MAX_THREADS)
    }

    @Test fun bothTakeFilesOfTheSameSize() {
        val file = write(ChartDng.encode(orientation = 1))
        // Nothing is written behind the chart, so this takes hardly any storage.
        file.resize(MAX_BYTES)
        NeutralRenderer.check(file)
        file.resize(MAX_BYTES + 1)
        assertEquals("The DNG is larger than ${MAX_BYTES shr 20} MiB.", refusal { NeutralRenderer.check(file) })
    }

    @Test fun bothTakeMosaicsOfTheSameSize() {
        val square = 4000
        assertEquals(MAX_PIXELS, square * square)
        for ((width, height) in listOf(MAX_SIDE to 2, 2 to MAX_SIDE, square to square)) {
            assertFalse("${width}x$height", isTooLarge(width, height))
        }
        // No two sides that are short enough make a smaller mosaic with too many pixels than the last one.
        for ((width, height) in listOf(MAX_SIDE + 1 to 2, 2 to MAX_SIDE + 1, 3727 to 4293)) {
            assertTrue("${width}x$height", isTooLarge(width, height))
        }
    }

    @Test fun bothTakePhotosOfTheSameLengthForGrain() {
        fun develop(length: Int) {
            val dng = ChartDng.encode(orientation = 1, across = 13) { put(Tag.DEFAULT_CROP_SIZE, longs(length, 4)) }
            NeutralRenderer.renderRegion(write(dng), Look.Tungsten, grain = true, region = Region(0, 0, 1, 1))
        }
        develop(MIN_GRAIN_SIDE)
        val short = MIN_GRAIN_SIDE - 1
        assertEquals(
            "The photo is ${short}x4. Film grain needs $MIN_GRAIN_SIDE pixels on the long side.",
            refusal { develop(short) },
        )
    }

    /** The chart only claims to have this size, so the engine refuses it either way. What counts is why. */
    private fun isTooLarge(width: Int, height: Int): Boolean {
        val file = write(ChartDng.encode(orientation = 1) {
            put(Tag.IMAGE_WIDTH, longs(width))
            put(Tag.IMAGE_LENGTH, longs(height))
        })
        return refusal { NeutralRenderer.check(file) }.startsWith("The mosaic is ${width}x$height.")
    }

    private fun refusal(attempt: () -> Unit): String =
        checkNotNull(assertThrows(IllegalArgumentException::class.java) { attempt() }.message)

    private fun write(dng: ByteArray): File = folder.newFile().apply { writeBytes(dng) }

    private fun File.resize(bytes: Long) = RandomAccessFile(this, "rw").use { it.setLength(bytes) }
}
