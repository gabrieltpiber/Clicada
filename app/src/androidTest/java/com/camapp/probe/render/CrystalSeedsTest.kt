package com.camapp.probe.render

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A seed that isn't of the file as it is now would give a photo the crystals of another one. */
class CrystalSeedsTest {
    @get:Rule val folder = TemporaryFolder()

    /** To these, every file was last changed an hour ago. */
    private val seeds = CrystalSeeds(now = { System.currentTimeMillis() + 3_600_000 })

    /** One for each part that was read, and one more to find the end of the file. */
    private var checks = 0

    @Test fun readsAFileOnlyOnceAsLongAsItStaysTheSame() {
        val file = write("A negative")
        repeat(3) { assertSeed("A negative", file) }
        assertEquals(2, checks)
    }

    /** With the same size, and the same time as far as anyone can set it. */
    @Test fun noticesEveryKindOfChange() {
        val file = write("Negative 1")
        assertSeed("Negative 1", file)

        nextTick()
        file.writeText("Negative 2")
        assertTrue(file.setLastModified(MODIFIED))
        assertSeed("Negative 2", file)

        nextTick()
        val other = write("Negative 3")
        assertTrue(other.renameTo(file))
        assertSeed("Negative 3", file)

        nextTick()
        file.appendText(".")
        assertSeed("Negative 3.", file)
        assertEquals(4 * 2, checks)
    }

    /** Two changes within a tick of the clock leave the same time behind. */
    @Test fun doesNotTrustAFileThatHasOnlyJustChanged() {
        val seeds = CrystalSeeds()
        val file = folder.newFile()
        for (number in 100..200) {
            file.writeText("Negative $number")
            assertSeed("Negative $number", file, seeds)
        }
    }

    @Test fun keepsTheSeedOnceTheFileHasSettled() {
        val seeds = CrystalSeeds()
        val file = write("A negative")
        SystemClock.sleep(SETTLED_MILLIS)
        repeat(2) { assertSeed("A negative", file, seeds) }
        assertEquals(2, checks)
    }

    @Test fun keepsNoMoreThanTheLastSeeds() {
        val files = (1..17).map { write("Negative $it") }
        files.forEachIndexed { index, file -> assertSeed("Negative ${index + 1}", file) }
        checks = 0
        assertSeed("Negative 17", files.last())
        assertEquals(0, checks)
        assertSeed("Negative 1", files.first())
        assertEquals(2, checks)
    }

    @Test fun keepsNothingOfAFileThatWasNotReadToItsEnd() {
        val file = write("A negative")
        for (last in 1..2) {
            var checks = 0
            assertThrows(CancellationException::class.java) {
                seedOf(file, seeds) { if (++checks == last) throw CancellationException() }
            }
        }
        assertSeed("A negative", file)
        assertEquals(2, checks)
    }

    private fun write(text: String): File = folder.newFile().apply {
        writeText(text)
        assertTrue(setLastModified(MODIFIED))
    }

    /** Lets the clock of the file system move on. */
    private fun nextTick() = SystemClock.sleep(50)

    private fun assertSeed(text: String, file: File, seeds: CrystalSeeds = this.seeds) {
        val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        assertEquals(text, ByteBuffer.wrap(hash).long, seedOf(file, seeds) { checks++ })
    }

    private fun seedOf(file: File, seeds: CrystalSeeds, checkActive: () -> Unit): Long =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { seeds.of(it, checkActive) }

    private companion object {
        const val MODIFIED = 1_700_000_000_000
    }
}
