package com.camapp.probe

import com.camapp.probe.render.Look
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NewPhotoLookTest {
    @get:Rule val folder = TemporaryFolder()

    private val file by lazy { File(folder.root, "new-photo-look.txt") }
    private val synced = mutableListOf<File>()
    private val saved by lazy { NewPhotoLook(file) { synced += it } }

    @Test fun startsAsDaylight() {
        assertEquals(Look.Daylight, saved.read())
        assertFalse(file.exists()) // Reading leaves nothing behind.
    }

    /** Each replaces the one before, whose name can be longer. */
    @Test fun readsBackEveryLookOnOffer() {
        val offered = Look.entries.filter { it.offered }
        assertTrue(offered.containsAll(listOf(Look.Neutral, Look.Ortho)))
        for (look in offered) {
            saved.write(look)
            assertEquals(look, saved.read())
            assertEquals(look, NewPhotoLook(file) {}.read())
        }
        assertEquals(listOf(file), folder.root.listFiles().orEmpty().toList())
    }

    @Test fun replacesWhatWasSavedBeforeAndMakesThatLast() {
        file.writeText(Look.BleachBypass.name)
        val seen = mutableListOf<String>()
        NewPhotoLook(file) {
            assertEquals(folder.root.absoluteFile, it)
            seen += file.readText()
        }.write(Look.Ochre)
        assertEquals(listOf(Look.Ochre.name), seen) // Synced once, after the new file was in place.
        assertEquals(Look.Ochre, saved.read())
        assertEquals(listOf(file), folder.root.listFiles().orEmpty().toList())
    }

    @Test fun refusesALookThatIsNoLongerOffered() {
        saved.write(Look.Silver)
        assertThrows(IllegalArgumentException::class.java) { saved.write(Look.BlackSun) }
        assertEquals(Look.Silver, saved.read())
    }

    @Test fun startsOverIfTheFileMakesNoSense() {
        val nonsense = listOf("", "BlackSun", "Sepia", "silver", "Silver\nSilver", "\u0000\u0000")
        for (text in nonsense) {
            file.writeText(text)
            assertEquals(text, Look.Daylight, saved.read())
        }
        file.writeBytes(ByteArray(64) { -1 })
        assertEquals(Look.Daylight, saved.read())
        saved.write(Look.Silver)
        assertEquals(Look.Silver, saved.read())
    }

    /** As after a crash in the middle of a write. */
    @Test fun anUnfinishedWriteChangesNothing() {
        saved.write(Look.Silver)
        val unfinished = File(folder.root, "${file.name}.part").apply { writeText("Mid") }
        assertEquals(Look.Silver, saved.read())
        saved.write(Look.Ochre)
        assertEquals(Look.Ochre, saved.read())
        assertFalse(unfinished.exists())
    }

    @Test fun aFailedWriteKeepsWhatWasThere() {
        saved.write(Look.Silver)
        assertTrue(File(folder.root, "${file.name}.part").mkdir()) // Nothing can be written there.
        synced.clear()
        assertThrows(IOException::class.java) { saved.write(Look.Ochre) }
        assertEquals(emptyList<File>(), synced)
        assertEquals(Look.Silver, saved.read())
    }

    @Test fun startsAsDaylightIfTheFileCannotBeRead() {
        assertTrue(file.mkdir())
        assertEquals(Look.Daylight, saved.read())
    }
}
