package com.camapp.probe

import android.net.Uri
import com.camapp.probe.queue.Stage
import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.Aspect
import com.camapp.probe.render.CameraKit
import com.camapp.probe.render.ChartDng
import com.camapp.probe.render.FilmBody
import com.camapp.probe.render.Look
import com.camapp.probe.render.Optic
import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Prints of a photo can change in every way, and what it was taken with stays. Neither touches the camera. */
internal class DarkroomPrintTest : QueuedDarkroom() {
    private val tuned = Adjustments(stops = 1f)
    private val kit = CameraKit(FilmBody.HalfFrame, Optic.SoftFocus, 70)
    private val taken = Recipe(Look.Ochre, kit = kit)

    @Test fun aPrintChangesApartFromTheCameraAndGoesBackToHowItWasTaken() {
        onMain { model.chooseCameraKit(kit) }
        open(taken)
        onMain {
            model.choose(Look.Silver)
            model.adjust(tuned)
            model.chooseBody(FilmBody.MediumFormat)
            model.chooseOptic(Optic.PlasticGlass)
            model.chooseAspect(Aspect.Square)
        }
        val edited = Recipe(Look.Silver, adjustments = tuned, kit = CameraKit(FilmBody.MediumFormat, Optic.PlasticGlass, 70, Aspect.Square))
        awaitScan(edited)
        awaitQueued(edited)
        onMain {
            assertEquals(taken, model.originalRecipe)
            assertEquals(kit, model.cameraKit)
        }

        // It is still known after a restart, and so is the print.
        reopen()
        awaitScan(edited)
        awaitOriginal(taken)
        onMain { model.resetPrint() }
        awaitScan(taken)
        awaitQueued(taken)
        assertEquals("The negative CAM_1_1.dng", File(originals, "CAM_1_1.dng").readText())
    }

    @Test fun grainKeepsTheKitUntilThePrintIsReset() {
        open(taken)
        onMain { model.setGrain(true) }
        val grainy = awaitScan(taken.grainy)
        await { frame(1)?.takeIf { it.scan?.recipe == grainy.recipe.format() } }
        assertEquals(taken.grainy.format(), onMain { frame(1)?.recipe })

        // The original is on screen already, but the grain still has to go.
        onMain { model.compareOriginal() }
        awaitScan(taken)
        onMain {
            model.setGrain(false)
            assertFalse(model.comparing)
        }
        awaitQueued(taken)
        onMain { model.closeFrame() }
        onMain { model.open(frame(1)!!) }
        awaitScan(taken)
    }

    @Test fun comparesThePrintWithTheOriginalAndWithNeutral() {
        open(taken)
        onMain {
            model.compareOriginal() // It is no different yet.
            assertFalse(model.comparing)
            model.choose(Look.Silver)
        }
        val silver = Recipe(Look.Silver, kit = kit)
        val print = awaitScan(silver)
        onMain { model.compareOriginal() }
        awaitScan(taken)
        assertEquals(silver, onMain { model.compared })
        onMain { model.compare() }
        awaitScan(Recipe(Look.Neutral, kit = kit))
        onMain {
            assertEquals(silver, model.compared)
            model.compare()
            assertFalse(model.comparing)
            assertSame(print, model.frame?.scan)
            model.compareOriginal()
        }
        awaitScan(taken)
        awaitQueued(silver) // A comparison is never remembered.
        onMain {
            model.compareOriginal()
            assertNull(model.compared)
            assertEquals(silver, model.frame?.recipe)
            model.compareOriginal()
            model.resetPrint()
            assertFalse(model.comparing)
        }
        awaitScan(taken)
        awaitQueued(taken)
    }

    /** Both comparisons then show the same, but they are still two. */
    @Test fun aNeutralOriginalIsToldApartFromTheComparisonWithNeutral() {
        val neutral = Recipe(Look.Neutral, kit = kit)
        open(neutral)
        onMain { model.choose(Look.Silver) }
        val silver = Recipe(Look.Silver, kit = kit)
        val print = awaitScan(silver)
        onMain { model.compare() }
        val shown = awaitScan(neutral)
        onMain {
            assertFalse(model.showingOriginal)
            model.compareOriginal()
            assertTrue(model.showingOriginal)
            assertEquals(silver, model.compared)
            assertSame(shown, model.frame?.scan)
            model.compare()
            assertTrue(model.comparing && !model.showingOriginal)
            model.compareOriginal()
            model.compareOriginal()
            assertFalse(model.comparing || model.showingOriginal)
            assertSame(print, model.frame?.scan)
        }
    }

    @Test fun aPhotoWithoutAKitOnlyGetsOneOnceThatChanges() {
        val plain = Recipe(Look.Ochre)
        open(plain)
        onMain {
            model.choose(Look.Silver)
            model.adjust(tuned)
            // What it counts as already.
            model.chooseBody(CameraKit().body)
            model.chooseOptic(CameraKit().optic)
            model.chooseAspect(CameraKit().aspect)
        }
        val edited = Recipe(Look.Silver, adjustments = tuned)
        awaitScan(edited)
        onMain { model.chooseBody(FilmBody.Super16) }
        awaitScan(edited.copy(kit = CameraKit(FilmBody.Super16)))
        onMain { model.chooseAspect(Aspect.Wide) }
        awaitScan(edited.copy(kit = CameraKit(FilmBody.Super16, aspect = Aspect.Wide)))
        onMain { model.resetPrint() }
        awaitScan(plain)
    }

    /** All that is left then is the note beside the original. */
    @Test fun aCaptureKeepsItsKitIfTheAppStopsBeforeItIsOnTheRoll() {
        val bytes = "A negative".toByteArray()
        closeDarkrooms()
        val capture = Negatives(originals).capture(bytes.size.toLong(), taken) { it.write(bytes) }
        assertTrue(capture.noted)
        startQueue()
        model = darkroom()
        val entry = awaitStage(1, Stage.Waiting)
        assertEquals(taken.format() to taken.format(), entry.recipe to entry.firstRecipe)
        assertArrayEquals(bytes, entry.original.readBytes())
    }

    @Test fun theCameraKeepsItsKitAndImportsDoNotGetIt() {
        assertEquals(CameraKit(), onMain { model.cameraKit })
        onMain { model.chooseCameraKit(kit) }
        closeDarkrooms()
        model = darkroom()
        assertEquals(kit, onMain { model.cameraKit })

        val source = File(folder.root, "picked").apply { writeBytes(ChartDng.encode(orientation = 1)) }
        onMain { model.importDng(Uri.fromFile(source)) }
        assertEquals(Recipe().format(), awaitStage(1, Stage.Waiting).firstRecipe)
    }

    @Test fun saysWhenTheKitCannotBeRemembered() {
        val file = File(originals, "camera-kit.txt")
        // A directory with something in it can't be replaced by a file.
        assertTrue(File(file, "in the way").mkdirs())
        onMain { model.chooseCameraKit(kit) }
        val notice = await { model.newPhotoLookProblem }
        assertTrue(notice.text, notice.failed && "camera" in notice.text)
        assertEquals(kit, onMain { model.cameraKit })

        // The user leaves to make room, and comes back.
        assertTrue(file.deleteRecursively())
        onMain {
            model.setVisible(false)
            model.setVisible(true)
        }
        await { (model.newPhotoLookProblem == null).takeIf { it } }
        assertEquals(kit, NewPhotoKit(file).read())
    }

    /** Takes a photo with [recipe] and opens it. */
    private fun open(recipe: Recipe) {
        show()
        capture("CAM_1_1.dng", recipe.look, recipe.kit)
        val entry = awaitStage(1, Stage.Ready)
        onMain { model.open(entry) }
        awaitScan(recipe)
        awaitOriginal(recipe)
    }

    private fun reopen() {
        closeDarkrooms()
        startQueue()
        model = darkroom()
        val entry = awaitStage(1, Stage.Ready)
        onMain { model.open(entry) }
    }

    private fun awaitOriginal(recipe: Recipe) = assertEquals(recipe, await { model.originalRecipe })

    private fun awaitScan(recipe: Recipe): Scan.Ready =
        await { (model.frame?.scan as? Scan.Ready)?.takeIf { it.recipe == recipe } }

    /** Waits until the queue has the photo as [recipe], with a scan of just that. */
    private fun awaitQueued(recipe: Recipe) = await {
        frame(1)?.takeIf { it.stage == Stage.Ready && it.recipe == recipe.format() && it.scan?.recipe == it.recipe }
    }
}
