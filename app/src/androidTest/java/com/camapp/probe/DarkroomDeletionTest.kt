package com.camapp.probe

import android.net.Uri
import android.os.SystemClock
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.queue.Stage
import com.camapp.probe.render.ChartDng
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

/** That a deletion neither gets in the way of anything nor leaves anything behind. */
internal class DarkroomDeletionTest : QueuedDarkroom() {
    private val gate = Gate()

    @Test fun deletingAnOpenPhotoClosesItAndRemovesEverything() {
        val entry = developed()
        onMain { model.open(entry) }
        await { model.frame?.scan as? Scan.Ready }
        onMain {
            model.deleteFrame(1)
            assertNull(model.frame)
        }
        assertDeleted("001")
        await { model.queueFrames.value?.isEmpty()?.takeIf { it } }
        assertFalse(entry.original.exists() || entry.scan!!.jpeg.exists())

        // The queue carries on with the others.
        capture("CAM_2_1.dng")
        awaitStage(2, Stage.Ready)
    }

    @Test fun theQueueNeverStartsOnAnOpenPhotoThatIsBeingDeleted() {
        show()
        val original = File(originals, "CAM_1_1.dng")
        stuck = original
        capture(original.name)
        val entry = awaitStage(1, Stage.Developing)
        onMain { model.open(entry) }
        await { renders.get().takeIf { it == 2 } } // The editor's own.
        onMain { model.deleteFrame(1) }
        assertDeleted("001")
        SystemClock.sleep(300) // Long enough to start, if it was going to.
        assertEquals(2, renders.get())
        assertFalse(original.exists())
    }

    @Test fun aDeletionWaitsForTheRenderOfTheOpenPhoto() {
        val finished = AtomicBoolean()
        // Deaf to a cancellation, like the engine between two checks.
        model = darkroom(develop = { file, recipe, _ ->
            gate.pass()
            finished.set(file.isFile)
            render(file, recipe) {}
        })
        val original = capture("CAM_1_1.dng")
        val entry = awaitStage(1, Stage.Waiting)
        try {
            onMain { model.open(entry) }
            gate.awaitArrival()
            onMain {
                model.deleteFrame(1)
                assertNull(model.frame)
            }
            SystemClock.sleep(300)
            assertTrue(original.exists())
            assertEquals(Task.Delete, onMain { model.status })
        } finally {
            gate.open()
        }
        assertDeleted("001")
        assertTrue(finished.get())
        assertFalse(original.exists())
        assertNull(onMain { model.frame })
    }

    @Test fun aDeletionWaitsForARunningExport() {
        model = darkroom { target ->
            gate.pass()
            app.contentResolver.openOutputStream(target, "wt")
        }
        val original = capture("CAM_1_1.dng")
        val bytes = original.readBytes()
        val entry = awaitStage(1, Stage.Waiting)
        val copy = folder.newFile()
        try {
            onMain { model.exportOriginal(entry.negative, Uri.fromFile(copy)) }
            gate.awaitArrival()
            onMain { model.deleteFrame(1) }
            SystemClock.sleep(300)
            assertTrue(original.exists())
            assertTrue(onMain { model.busy })
        } finally {
            gate.open()
        }
        assertDeleted("001")
        assertFalse(original.exists())
        assertArrayEquals(bytes, copy.readBytes())
        assertNoStatusLeft(entry)
    }

    @Test fun aDeletionWaitsUntilAJpegIsSaved() = assertDeletionWaitsForASave { developed() }

    @Test fun aDeletionWaitsUntilTheJpegOfAMissingOriginalIsSaved() = assertDeletionWaitsForASave {
        val made = developed()
        closeDarkrooms()
        assertTrue(made.original.delete())
        startQueue()
        model = darkroom()
        await { frame(1)?.takeIf { it.originalMissing } }
    }

    private fun assertDeletionWaitsForASave(prepare: () -> QueueFrame) {
        val entry = prepare()
        val saves = mutableListOf<String>()
        model = darkroom(publish = { name, _ ->
            gate.pass()
            saves += name
            PublishResult.Published
        })
        await { frame(1) }
        onMain { model.open(entry) }
        val scan = await { model.frame?.scan as? Scan.Ready }
        try {
            onMain { model.saveJpeg(entry.negative, scan) }
            gate.awaitArrival()
            onMain { model.deleteFrame(1) }
            SystemClock.sleep(300)
            assertTrue(entry.scan!!.jpeg.exists())
            assertEquals(Task.Delete, onMain { model.status })
            assertNotNull(onMain { frame(1) })
        } finally {
            gate.open()
        }
        assertDeleted("001")
        assertEquals(listOf(jpegName(entry.negative, scan.recipe)), saves)
        assertFalse(entry.scan!!.jpeg.exists())
        assertNoStatusLeft(entry)
    }

    @Test fun nothingOfADeletedPhotoIsSaved() {
        val entry = developed()
        model = darkroom(publish = { _, _ -> throw AssertionError("Saved a deleted photo") })
        await { frame(1) }
        onMain { model.open(entry) }
        val scan = await { model.frame?.scan as? Scan.Ready }
        onMain { model.deleteFrame(1) }
        assertDeleted("001")

        onMain {
            model.develop(entry.negative, scan.recipe)
            model.saveJpeg(entry.negative, scan)
        }
        val refusal = await { model.status as? Notice }
        assertTrue(refusal.text, refusal.failed && "deleted" in refusal.text)
    }

    @Test fun nothingIsDeletedDuringAnImport() {
        val original = capture("CAM_1_1.dng")
        awaitStage(1, Stage.Waiting)
        val source = File(folder.root, "picked").apply { writeBytes(ChartDng.encode(orientation = 1)) }
        onMain {
            model.importDng(Uri.fromFile(source))
            model.deleteFrame(1)
            assertEquals(Task.Import, model.status)
        }
        val notice = await { model.status as? Notice }
        assertTrue(notice.text, notice.text.startsWith("Imported"))
        awaitStage(2, Stage.Waiting)
        assertNotNull(onMain { frame(1) })
        assertTrue(original.exists())
    }

    @Test fun deletesOnePhotoAtATime() {
        model = darkroom { target ->
            gate.pass()
            app.contentResolver.openOutputStream(target, "wt")
        }
        capture("CAM_1_1.dng")
        val first = awaitStage(1, Stage.Waiting)
        val second = capture("CAM_2_1.dng")
        awaitStage(2, Stage.Waiting)
        try {
            onMain { model.exportOriginal(first.negative, Uri.fromFile(folder.newFile())) }
            gate.awaitArrival()
            onMain {
                model.deleteFrame(1)
                model.deleteFrame(2)
            }
        } finally {
            gate.open()
        }
        assertDeleted("001")
        assertNotNull(onMain { frame(2) })
        assertTrue(second.exists())
    }

    @Test fun aDeletionThatFailsIsReported() {
        val original = capture("CAM_1_1.dng")
        awaitStage(1, Stage.Waiting)
        // A directory with something in it can't be deleted like a file.
        assertTrue(original.delete() && original.mkdir())
        val obstacle = File(original, "in the way").apply { writeText("") }
        onMain { model.deleteFrame(1) }
        val notice = await { model.status as? Notice }
        assertTrue(notice.text, notice.failed && "001" in notice.text)
        assertTrue(obstacle.delete())
    }

    private fun assertDeleted(label: String) {
        val notice = await { model.status as? Notice }
        assertFalse(notice.text, notice.failed)
        assertTrue(notice.text, label in notice.text)
    }

    /** Opens the deleted photo once more, as its status would only be seen there. */
    private fun assertNoStatusLeft(entry: QueueFrame) {
        instrumentation.waitForIdleSync()
        onMain {
            model.develop(entry.negative, Recipe())
            assertNull(model.status)
        }
    }
}
