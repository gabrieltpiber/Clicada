package com.camapp.probe

import com.camapp.probe.render.Aspect
import com.camapp.probe.render.CameraKit
import com.camapp.probe.render.FilmBody
import com.camapp.probe.render.Optic
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NewPhotoKitTest {
    @get:Rule val folder = TemporaryFolder()

    private val file by lazy { File(folder.root, "camera-kit.txt") }
    private val saved by lazy { NewPhotoKit(file) {} }
    private val soft = CameraKit(FilmBody.MediumFormat, Optic.SoftFocus, 70, Aspect.Square)

    @Test fun startsAsTheUsualOne() {
        assertEquals(CameraKit(), saved.read())
        assertFalse(file.exists())
    }

    @Test fun readsBackTheLastChoice() {
        for (kit in listOf(soft, CameraKit(FilmBody.Super16, focalMm = 50), CameraKit())) {
            saved.write(kit)
            assertEquals(kit, NewPhotoKit(file) {}.read())
        }
        assertEquals(listOf(file), folder.root.listFiles().orEmpty().toList())
    }

    @Test fun startsOverIfTheFileMakesNoSense() {
        for (text in listOf("", "body=Disc", "focal=wide", "aspect=Round", "\u0000\u0000")) {
            file.writeText(text)
            assertEquals(text, CameraKit(), saved.read())
        }
        assertTrue(file.delete() && file.mkdir())
        assertEquals(CameraKit(), saved.read())
    }

    @Test fun readsAChoiceFromBeforeThereWereAspects() {
        file.writeText("body=MediumFormat\noptic=SoftFocus\nfocal=70")
        val kit = soft.copy(aspect = Aspect.Full)
        assertEquals(kit, saved.read())
        saved.write(kit)
        assertEquals("body=MediumFormat\noptic=SoftFocus\nfocal=70\naspect=Full", file.readText())
    }

    @Test fun aFailedWriteKeepsWhatWasThere() {
        saved.write(soft)
        assertTrue(File(folder.root, "${file.name}.part").mkdir()) // Nothing can be written there.
        assertThrows(IOException::class.java) { saved.write(CameraKit()) }
        assertEquals(soft, saved.read())
    }
}
