package com.camapp.probe

import com.camapp.probe.queue.RecipeNotes
import com.camapp.probe.render.Look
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
    private var longSide = 4080
    private var syncDirectory: (File) -> Unit = {}
    private val notes by lazy { RecipeNotes(folder.root) { syncDirectory(it) } }
    private val negatives by lazy { Negatives(folder.root, { verdict(it); longSide }, notes) }
    private val dng = ByteArray(5000) { (it * 7).toByte() }
    private val silver = Recipe(Look.Silver)

    @Test fun keepsEveryByteOfAnImport() {
        val saved = admit()

        assertArrayEquals(dng, saved.readBytes())
        val listed = negatives.list().single()
        assertEquals(saved, listed.file)
        assertEquals(dng.size.toLong(), listed.size)
        assertTrue(listed.imported)
        assertEquals(listed, negatives.find(saved.name))
    }

    @Test fun importsTheSameFileTwiceAsSeparateOriginals() {
        admit()
        admit()

        assertEquals(2, negatives.list().size)
    }

    @Test fun judgesTheWholeFileBeforeItBecomesAnOriginal() {
        var judged = emptyList<String>()
        verdict = { file ->
            assertArrayEquals(dng, file.readBytes())
            judged = files()
        }

        val saved = admit()

        assertEquals(listOf("${saved.nameWithoutExtension}.part"), judged)
        assertEquals(listOf(saved.name, noteOf(saved)), files())
    }

    /** At any moment that the app could stop, an original without its note must not be there. */
    @Test fun anOriginalIsNeverThereWithoutItsRecipe() {
        var synced = emptyList<String>()
        syncDirectory = { synced = files() }

        val saved = admit()

        assertEquals(listOf("${saved.nameWithoutExtension}.part", noteOf(saved)), synced)
        assertEquals(silver.format(), notes.find(saved))
    }

    /** It would only fail otherwise. What the user asks for later is another matter. */
    @Test fun anImportThatIsTooSmallForGrainGoesWithout() {
        val clouds = Recipe.starting(Look.Silver)
        for ((pixels, recipe) in listOf(999 to silver, 1000 to clouds, 4080 to clouds)) {
            longSide = pixels
            val import = negatives.admit(dng.inputStream(), clouds)
            assertEquals("At $pixels", recipe, import.recipe)
            assertEquals("At $pixels", recipe.format(), notes.find(import.file))
        }
    }

    /** It can be imported again, which is better than finding it with another look one day. */
    @Test fun refusesAnImportWhoseRecipeCannotBeNoted() {
        val full = IOException("No space left")
        syncDirectory = { throw full }

        val refusal = assertThrows(IllegalArgumentException::class.java) { admit() }

        assertSame(full, refusal.cause)
        assertTrue(refusal.message, "look" in refusal.message.orEmpty())
        assertEquals(emptyList<String>(), files())

        syncDirectory = {}
        assertEquals(silver.format(), notes.find(admit()))
    }

    /** It can't be taken again. */
    @Test fun keepsACaptureWhoseRecipeCannotBeNotedAndSaysSo() {
        syncDirectory = { throw IOException("No space left") }

        val capture = capture()

        assertFalse(capture.noted)
        assertArrayEquals(dng, capture.file.readBytes())
        assertEquals(capture.file, negatives.list().single().file)
    }

    @Test fun notesTheRecipeOfACapture() {
        val capture = capture()

        assertTrue(capture.noted)
        assertFalse(negatives.list().single().imported)
        assertEquals(silver.format(), notes.find(capture.file))
    }

    @Test fun anImportNeedsRoomToDevelopButAPhotoThatWasTakenIsKept() {
        val asked = mutableListOf<Long>()
        val full = Negatives(folder.root, { longSide }, notes) { asked += it; false }

        val refusal = assertThrows(IllegalArgumentException::class.java) { full.admit(dng.inputStream(), silver) }

        assertEquals(LOW_STORAGE, refusal.message)
        assertEquals(listOf(96L shl 20), asked)
        assertEquals(emptyList<String>(), files())

        val taken = full.capture(dng.size.toLong(), silver) { it.write(dng) }
        assertArrayEquals(dng, taken.file.readBytes())
    }

    @Test fun dropsACaptureThatCannotBeWritten() {
        assertThrows(IOException::class.java) {
            negatives.capture(dng.size.toLong(), silver) { throw IOException("No space left") }
        }

        assertEquals(emptyList<String>(), files())
    }

    @Test fun dropsWhateverIsRefused() {
        val refusals = listOf(IllegalArgumentException("This isn't a DNG file."), IOException("unplugged"), OutOfMemoryError())
        for (refusal in refusals) {
            verdict = { throw refusal }

            assertSame(refusal, assertThrows(refusal.javaClass) { admit() })
            assertEquals(emptyList<String>(), files())
        }
    }

    @Test fun dropsAnEmptyFile() {
        assertThrows(IllegalStateException::class.java) { admit(ByteArray(0).inputStream()) }

        assertEquals(emptyList<String>(), files())
    }

    @Test fun stopsCopyingAtTheLimit() {
        val endless = Endless()
        verdict = { fail("Judged a file that was cut off") }

        val refusal = assertThrows(IllegalArgumentException::class.java) { admit(endless) }

        assertTrue(refusal.message, "96 MiB" in refusal.message.orEmpty())
        assertTrue("Read ${endless.served} bytes", endless.served < (97L shl 20))
        assertEquals(emptyList<String>(), files())
    }

    @Test fun dropsAnImportWhoseSourceFails() {
        val broken = object : InputStream() {
            override fun read(): Int = throw IOException("unplugged")
        }

        assertThrows(IOException::class.java) {
            admit(SequenceInputStream(dng.copyOf(100).inputStream(), broken))
        }

        assertEquals(emptyList<String>(), files())
    }

    /** The camera may be writing its own .part file at the same time. */
    @Test fun clearsOnlyTheLeftoversOfEarlierImports() {
        for (name in listOf("CAM_1_1", "IMP_1_1")) {
            file("$name.part")
            file("$name.recipe")
        }

        val saved = admit()

        assertEquals(listOf("CAM_1_1.part", "CAM_1_1.recipe", saved.name, noteOf(saved)), files())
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

    private fun capture() = negatives.capture(dng.size.toLong(), silver) { it.write(dng) }

    private fun admit(source: InputStream = dng.inputStream()) = negatives.admit(source, silver).file

    private fun noteOf(original: File) = "${original.nameWithoutExtension}.recipe"

    private fun file(name: String) = File(folder.root, name).apply { writeText("x") }

    private fun files() = folder.root.list().orEmpty().sorted()

    private class Endless : InputStream() {
        var served = 0L
        override fun read(): Int = 0.also { served++ }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = length.also { served += it }
    }
}
