package com.camapp.probe

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Judging a file takes the engine, which only runs on Android. Here [verdict] stands in for it. */
class NegativesTest {
    @get:Rule val folder = TemporaryFolder()

    private var verdict: (File) -> Unit = {}
    private val negatives by lazy { Negatives(folder.root) { verdict(it) } }
    private val dng = ByteArray(5000) { (it * 7).toByte() }

    @Test fun keepsEveryByteOfAnImport() {
        val saved = negatives.admit(dng.inputStream())

        assertArrayEquals(dng, saved.readBytes())
        val listed = negatives.list().single()
        assertEquals(saved, listed.file)
        assertEquals(dng.size.toLong(), listed.size)
        assertTrue(listed.imported)
        assertEquals(listed, negatives.find(saved.name))
    }

    @Test fun importsTheSameFileTwiceAsSeparateOriginals() {
        negatives.admit(dng.inputStream())
        negatives.admit(dng.inputStream())

        assertEquals(2, negatives.list().size)
    }

    @Test fun judgesTheWholeFileBeforeItBecomesAnOriginal() {
        var judged = emptyList<String>()
        verdict = { file ->
            assertArrayEquals(dng, file.readBytes())
            judged = files()
        }

        val saved = negatives.admit(dng.inputStream())

        assertEquals(listOf("${saved.nameWithoutExtension}.part"), judged)
        assertEquals(listOf(saved.name), files())
    }

    @Test fun dropsWhateverIsRefused() {
        val refusals = listOf(IllegalArgumentException("This isn't a DNG file."), IOException("unplugged"), OutOfMemoryError())
        for (refusal in refusals) {
            verdict = { throw refusal }

            assertSame(refusal, assertThrows(refusal.javaClass) { negatives.admit(dng.inputStream()) })
            assertEquals(emptyList<String>(), files())
        }
    }

    @Test fun dropsAnEmptyFile() {
        assertThrows(IllegalStateException::class.java) { negatives.admit(ByteArray(0).inputStream()) }

        assertEquals(emptyList<String>(), files())
    }

    @Test fun stopsCopyingAtTheLimit() {
        val endless = Endless()
        verdict = { fail("Judged a file that was cut off") }

        val refusal = assertThrows(IllegalArgumentException::class.java) { negatives.admit(endless) }

        assertTrue(refusal.message, "96 MiB" in refusal.message.orEmpty())
        assertTrue("Read ${endless.served} bytes", endless.served < (97L shl 20))
        assertEquals(emptyList<String>(), files())
    }

    @Test fun dropsAnImportWhoseSourceFails() {
        val broken = object : InputStream() {
            override fun read(): Int = throw IOException("unplugged")
        }

        assertThrows(IOException::class.java) {
            negatives.admit(SequenceInputStream(dng.copyOf(100).inputStream(), broken))
        }

        assertEquals(emptyList<String>(), files())
    }

    /** The camera may be writing its own .part file at the same time. */
    @Test fun clearsOnlyTheLeftoversOfEarlierImports() {
        file("CAM_1_1.part")
        file("IMP_1_1.part")

        val saved = negatives.admit(dng.inputStream())

        assertEquals(listOf("CAM_1_1.part", saved.name), files())
    }

    @Test fun listsNewestFirstWhateverTheSource() {
        file("IMP_1_1.dng").setLastModified(1_000_000)
        file("CAM_2_1.dng").setLastModified(2_000_000)
        file("IMP_3_1.dng").setLastModified(3_000_000)
        file("CAM_4_1.part").setLastModified(4_000_000)

        assertEquals(listOf("IMP_3_1.dng", "CAM_2_1.dng", "IMP_1_1.dng"), negatives.list().map { it.file.name })
        assertEquals(listOf(true, false, true), negatives.list().map { it.imported })
    }

    @Test fun findsNothingForAMissingName() = assertNull(negatives.find("CAM_1_1.dng"))

    private fun file(name: String) = File(folder.root, name).apply { writeText("x") }

    private fun files() = folder.root.list().orEmpty().sorted()

    private class Endless : InputStream() {
        var served = 0L
        override fun read(): Int = 0.also { served++ }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = length.also { served += it }
    }
}
