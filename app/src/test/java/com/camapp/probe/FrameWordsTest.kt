package com.camapp.probe

import com.camapp.probe.queue.CachedScan
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.queue.Stage
import com.camapp.probe.resources.Heat
import com.camapp.probe.resources.ResourceState
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class FrameWordsTest {
    private val fine = ResourceState(visible = true)
    private val scan = CachedScan("", 3, 2, File("scan.jpg"), File("thumbnail.jpg"))

    @Test fun namesAFrameByItsNumberAndStage() {
        assertEquals("014", frame(Stage.Waiting).label)
        assertEquals("1234", frameLabel(1234))
        for (stage in Stage.entries) assertEquals(stage.name, frame(stage).state)
        assertEquals("Missing", frame(Stage.Ready, missing = true).state)
    }

    @Test fun saysWhatIsLeftOfAFrame() {
        val failed = frame(Stage.Failed, failure = "Too small.")
        assertEquals("Original safe. Couldn't develop. Too small.", failed.detail)
        assertTrue(failed.openable && failed.troubled)

        val gone = frame(Stage.Failed, missing = true, failure = "Gone.")
        assertEquals("Original unavailable.", gone.detail)
        assertFalse(gone.openable)

        val scanOnly = frame(Stage.Ready, missing = true).copy(scan = scan)
        assertTrue(scanOnly.detail.startsWith("Original unavailable.") && "JPEG" in scanOnly.detail)
        assertTrue(scanOnly.openable && scanOnly.troubled)

        assertTrue(frame(Stage.Waiting).detail.startsWith("Captured"))
        assertFalse(frame(Stage.Waiting).troubled)
    }

    @Test fun offersOnlyWhatAMissingOriginalLeaves() {
        assertEquals("Original unavailable. You can still save the JPEG.", missingNote(savable = true))
        assertEquals("Original unavailable.", missingNote(savable = false))
        assertTrue("export the original" in patienceNote(missing = false, grain = false))
        assertTrue("minutes" in patienceNote(missing = false, grain = true))
        for (grain in listOf(true, false)) assertFalse("export" in patienceNote(missing = true, grain))
    }

    @Test fun saysWhenPhotosCannotJoinTheRoll() {
        assertNull(joiningNote(0))
        assertTrue(joiningNote(1)!!.startsWith("The last photo is safe"))
        assertTrue(joiningNote(2)!!.startsWith("2 photos are safe"))
    }

    @Test fun explainsWhyTheQueueStandsStill() {
        val held = fine.copy(heat = Heat.DevelopmentHeld)
        for (stage in listOf(Stage.Waiting, Stage.Developing)) {
            val roll = listOf(frame(Stage.Ready), frame(stage))
            assertEquals("Keep Clicada open to develop. Leaving pauses the queue.", queueNotice(roll, false, fine, null))
            assertEquals("Development paused while your phone cools.", queueNotice(roll, false, held, null))
            // Resuming is up to the user, so that comes first even while the phone is hot.
            for (phone in listOf(fine, held)) {
                assertEquals("Development is paused.", queueNotice(roll, true, phone, null))
            }
            assertNotNull(queueNotice(roll, false, fine.copy(lowMemory = true), null))
        }
    }

    @Test fun mentionsOnlyAProblemOnceEverythingIsDeveloped() {
        val roll = listOf(frame(Stage.Ready), frame(Stage.Failed))
        assertNull(queueNotice(roll, true, fine.copy(heat = Heat.CameraHeld, lowMemory = true), null))
        for (problem in QueueProblem.entries) assertEquals(problem.text, queueNotice(roll, true, fine, problem))
    }

    private fun frame(stage: Stage, missing: Boolean = false, failure: String? = null) = QueueFrame(
        number = 14,
        original = File("CAM_1_1.dng"),
        originalMissing = missing,
        modified = 1,
        size = 24_000_000,
        recipe = "",
        stage = stage,
        failure = failure,
        scan = null,
    )
}
