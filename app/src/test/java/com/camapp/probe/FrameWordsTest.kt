package com.camapp.probe

import androidx.compose.ui.unit.dp
import com.camapp.probe.queue.CachedScan
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.queue.Stage
import com.camapp.probe.render.Aspect
import com.camapp.probe.render.CameraKit
import com.camapp.probe.render.FilmBody
import com.camapp.probe.render.Look
import com.camapp.probe.render.Optic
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

    @Test fun saysWhatAFrameLooksLikeOnceItIsDeveloped() {
        val kit = CameraKit(FilmBody.HalfFrame, Optic.SoftFocus)
        val taken = Recipe(Look.BleachBypass, kit = kit)
        val ready = frame(Stage.Ready).copy(recipe = taken.format(), firstRecipe = taken.format())
        assertEquals("Bleach Bypass" to "Half Frame, Soft Focus", ready.summary to ready.particulars)
        val cut = Recipe(Look.BleachBypass, kit = kit.copy(aspect = Aspect.ThreeTwo))
        assertEquals("Half Frame · 3:2, Soft Focus", ready.copy(recipe = cut.format()).particulars)
        assertEquals("Waiting", ready.copy(stage = Stage.Waiting).summary)
        assertEquals("Missing", ready.copy(originalMissing = true).summary)
        assertTrue(ready.copy(stage = Stage.Failed).particulars.startsWith("Original safe."))

        // Without a camera to name, or a recipe that makes sense, there is still where the photo came from.
        val plain = ready.copy(recipe = Recipe(Look.Silver).format())
        assertEquals("Silver" to plain.detail, plain.summary to plain.particulars)
        assertEquals("Ready" to frame(Stage.Ready).detail, frame(Stage.Ready).let { it.summary to it.particulars })
    }

    @Test fun namesAFilmWithWhatItsPicturesAreCutTo() {
        for (body in FilmBody.entries) assertEquals(body.label, body.labelWith(Aspect.Full))
        assertEquals("35 mm · 16:9", FilmBody.FullFrame.labelWith(Aspect.Wide))
        assertEquals("Medium Format · 1:1", FilmBody.MediumFormat.labelWith(Aspect.Square))
    }

    @Test fun marksOnlyFramesThatAreNoLongerWhatTheyWere() {
        val taken = Recipe(Look.Silver)
        val ready = frame(Stage.Ready).copy(recipe = taken.format(), firstRecipe = taken.format())
        assertFalse(ready.edited)
        assertTrue(ready.copy(recipe = Recipe(Look.Ochre).format()).edited)
        // The queue never has crystals in its own recipe.
        val grainy = scan.copy(recipe = taken.copy(grain = true).format())
        assertTrue(ready.copy(scan = grainy).edited)
        // A scan from before the last change says nothing about the next.
        assertFalse(ready.copy(stage = Stage.Waiting, scan = grainy).edited)
        assertFalse(frame(Stage.Ready).edited)
    }

    @Test fun aPhotoWithTheGrainItWasTakenWithIsAsShot() {
        val taken = Recipe.starting(Look.Silver)
        val waiting = frame(Stage.Waiting).copy(recipe = taken.format(), firstRecipe = taken.format())
        val ready = waiting.copy(stage = Stage.Ready, scan = scan.copy(recipe = taken.format()))
        for (frame in listOf(waiting, ready)) {
            assertEquals(taken, frame.print)
            assertFalse(frame.edited)
        }
        assertEquals("As shot", printStatus(taken, taken))
        assertEquals("Edited", printStatus(taken.smooth, taken))
        assertTrue(waiting.copy(recipe = taken.smooth.format()).edited)
    }

    @Test fun saysWhetherAPrintIsEditedOnlyOnceTheOriginalIsKnown() {
        val taken = Recipe(Look.Silver)
        assertNull(printStatus(taken, original = null))
        assertFalse(isEdited(taken, original = null))
        assertEquals("As shot", printStatus(taken, taken))
        assertEquals("Edited", printStatus(taken.copy(kit = CameraKit()), taken))
    }

    @Test fun turnsToTheNextFrameThatOpens() {
        val roll = (5L downTo 1L).map { number ->
            frame(Stage.Ready, missing = number == 3L).copy(number = number, original = File("CAM_$number.dng"))
        }
        fun from(number: Int, newer: Boolean) = roll.neighbour(File("CAM_$number.dng"), newer)?.number
        assertEquals(5L, from(4, newer = true))
        assertEquals(2L, from(4, newer = false))
        assertEquals(4L, from(2, newer = true))
        assertNull(from(5, newer = true))
        assertNull(from(1, newer = false))
        assertNull(from(9, newer = true))
    }

    @Test fun countsTheRoll() {
        assertNull(photoCount(0, roomy = true))
        assertEquals("1 photo", photoCount(1, roomy = true))
        assertEquals("12 photos", photoCount(12, roomy = false))
        assertEquals("12 photos, newest first", photoCount(12, roomy = true))
    }

    @Test fun fitsAsManyFramesInARowAsStayReadable() {
        assertEquals(2, rollColumns(360.dp, landscape = false, fontScale = 1f))
        assertEquals(4, rollColumns(740.dp, landscape = true, fontScale = 1f))
        assertEquals(2, rollColumns(360.dp, landscape = false, fontScale = .85f))
        assertEquals(1, rollColumns(360.dp, landscape = false, fontScale = 2f))
        assertEquals(2, rollColumns(740.dp, landscape = true, fontScale = 2f))
        assertEquals(5, rollColumns(1280.dp, landscape = true, fontScale = 1f))
    }

    @Test fun warnsBeforeALookIsGoneForGood() {
        assertTrue("can't go back" in replacementNote("Black Sun", recoverable = false))
        val note = replacementNote("Black Sun", recoverable = true)
        assertTrue(note, "Black Sun" in note && "Reset" in note && "can't go back" !in note)
    }

    @Test fun offersOnlyWhatAMissingOriginalLeaves() {
        assertEquals("Original unavailable. You can still save the JPEG.", missingNote(savable = true))
        assertEquals("Original unavailable.", missingNote(savable = false))
        assertTrue("export the original" in patienceNote(missing = false, grain = false))
        assertTrue("turn grain off" in patienceNote(missing = false, grain = true))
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
            assertEquals("Keep clicada open to develop. Leaving pauses the queue.", queueNotice(roll, false, fine, null))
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
