package com.camapp.probe

import com.camapp.probe.raw.BayerDng
import com.camapp.probe.raw.TestDng
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NegativesTest {
    @get:Rule val folder = TemporaryFolder()

    private val negatives by lazy { Negatives(folder.root) }
    private val dng = TestDng().encode { x, y -> x * 40 + y }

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

    @Test fun refusesUnreadableFilesWithoutTrace() {
        val inputs = mapOf(
            "empty" to ByteArray(0),
            "a JPEG" to byteArrayOf(-1, -40, -1, -32) + ByteArray(5000),
            "cut short" to dng.copyOf(dng.size - 1),
        )
        for ((name, bytes) in inputs) {
            assertThrows(name, IllegalArgumentException::class.java) { negatives.admit(bytes.inputStream()) }
            assertEquals(name, emptyList<String>(), files())
        }
    }

    /** Each would import fine and then fail, or come out black or white, every time it is opened. */
    @Test fun refusesColourThatCannotBeDeveloped() {
        val diagonal = { top: Int, bottom: Int -> Array(9) { if (it % 4 == 0) top to bottom else 0 to 1 } }
        val edits = mapOf<String, TestDng.() -> Unit>(
            "no white" to { shot[50964] = signedRationals(*Array(9) { 0 to 1 }) },
            "negative white" to { shot[50964] = signedRationals(*diagonal(-1, 1)) },
            // The row adds up to 1 exactly, but to 0 in the renderer's precision.
            "white lost to rounding" to {
                val rows = diagonal(1, 1)
                rows[0] = Int.MAX_VALUE to 1
                rows[1] = 1 - Int.MAX_VALUE to 1
                shot[50964] = signedRationals(*rows)
            },
            "exposure beyond a float" to { shot[50730] = signedRationals(200 to 1) },
            "exposure that leaves black" to { shot[50730] = signedRationals(-200 to 1) },
            "undefined exposure" to { shot[50730] = signedRationals(0 to 0) },
            "zero calibration" to { shot[50723] = signedRationals(*diagonal(0, 1)) },
            "negative calibration" to { shot[50723] = signedRationals(*diagonal(-1, 1)) },
            "infinite calibration" to { shot[50723] = signedRationals(*diagonal(1, 0)) },
            "zero analog balance" to { shot[50727] = rationals(1 to 1, 0 to 1, 1 to 1) },
        )
        for ((name, edit) in edits) {
            val bytes = TestDng().apply(edit).encode()
            assertThrows(name, IllegalArgumentException::class.java) { negatives.admit(bytes.inputStream()) }
            assertEquals(name, emptyList<String>(), files())
        }
    }

    @Test fun stopsCopyingAtTheLimit() {
        val endless = Endless()

        val refusal = assertThrows(IllegalArgumentException::class.java) { negatives.admit(endless) }

        assertTrue(refusal.message, "96 MiB" in refusal.message.orEmpty())
        assertTrue("Read ${endless.served} bytes", endless.served < BayerDng.MAX_BYTES + (1 shl 20))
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
