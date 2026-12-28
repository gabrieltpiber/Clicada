package com.camapp.probe

import android.graphics.Bitmap
import android.os.PowerManager.THERMAL_STATUS_NONE
import android.os.PowerManager.THERMAL_STATUS_SEVERE
import android.os.SystemClock
import android.util.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.lifecycle.SavedStateHandle
import com.camapp.probe.Inspection.Outcome
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.queue.Stage
import com.camapp.probe.queue.photo
import com.camapp.probe.render.CameraKit
import com.camapp.probe.render.ChartDng
import com.camapp.probe.render.FilmBody
import com.camapp.probe.render.GrainTexture
import com.camapp.probe.render.Look
import com.camapp.probe.render.NeutralRenderer
import com.camapp.probe.render.Region
import com.camapp.probe.render.Tag
import com.camapp.probe.render.longs
import com.camapp.probe.resources.COOLING_MS
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.*
import org.junit.Test

/** Looks closer at photos. Only the first test does so through the real engine. */
internal class GrainInspectorTest : QueuedDarkroom() {
    private data class Part(val recipe: Recipe, val region: Region)

    /** The parts that were begun. */
    private val parts = CopyOnWriteArrayList<Part>()

    /** Whether parts don't end until this changes. */
    @Volatile private var held = false

    /** What the next parts throw instead of returning their pixels. */
    @Volatile private var partFailure: Throwable? = null

    private val inspector get() = model.inspector

    private fun renderPart(file: File, recipe: Recipe, region: Region, checkActive: () -> Unit): Bitmap {
        assertTrue(file.isFile)
        parts += Part(recipe, region)
        while (held) {
            checkActive()
            SystemClock.sleep(10)
        }
        partFailure?.let { throw it }
        return Bitmap.createBitmap(region.width, region.height, Bitmap.Config.ARGB_8888)
    }

    @Test fun showsTheSameGrainAgainAfterARestart() {
        for ((index, orientation) in listOf(1, 6).withIndex()) {
            val saved = SavedStateHandle()
            model = darkroom(saved, develop = ::renderJpeg)
            // As long as a whole frame, or each pixel would hold more grain, but narrow to be quick.
            val dng = ChartDng.encode(orientation, across = 51) {
                put(Tag.DEFAULT_CROP_SIZE, longs(ChartDng.CROP_WIDTH * 51, 12))
            }
            val file = File(originals, "CAM_${orientation}_1.dng").apply { writeBytes(dng) }
            model.registerCapture(file, Recipe(Look.Daylight))
            openPhoto(awaitStage(index + 1L, Stage.Waiting))
            onMain {
                model.inspect(InspectionMode.Grain)
                inspector.moveTo(.7f, .7f)
                inspector.step(if (orientation == 1) Direction.Right else Direction.Down)
            }
            val before = awaitField()
            val along = (4080 * .7f).toInt()
            assertEquals(
                if (orientation == 1) Region(along, 0, 256, 12) else Region(0, along, 12, 256),
                before.region,
            )
            assertEquals("Simulated grain", before.label)
            val (grainy, smooth) = listOf(true, false).map {
                NeutralRenderer.renderRegion(
                    file, Look.Daylight, grain = it, region = before.region, texture = GrainTexture.Clouds,
                )
            }
            assertTrue(grainy.sameAs(before.image.asAndroidBitmap()))
            assertFalse("There is no grain", smooth.sameAs(grainy))

            // All that is left after process death is what Android has saved.
            val kept = onMain { saved.keys().associateWith { saved.get<Any>(it) } }
            closeDarkrooms()
            model = darkroom(SavedStateHandle(kept), develop = ::renderJpeg)
            val after = awaitField()
            assertNotSame(before, after)
            assertEquals(before.recipe to before.region, after.recipe to after.region)
            assertSamePixels(before.image, after.image)
            onMain { model.closeFrame() }
        }
    }

    @Test fun quickStepsEndOnTheLastRegion() {
        openLargePhoto()
        held = true
        val expected = onMain {
            model.inspect(InspectionMode.Grain)
            repeat(3) { inspector.step(Direction.Right) }
            inspector.step(Direction.Down)
            assertEquals(Outcome.Waiting, inspector.view?.outcome)
            inspector.view!!.loupe.region
        }
        // Half of 256 pixels at a time, from the middle.
        assertEquals(Region(872 + 3 * 128, 622 + 128, 256, 256), expected)
        await { parts.find { it.region == expected } } // The ones before have made way for it.
        assertNull(onMain { inspector.view?.field })
        held = false
        assertEquals(expected, awaitField().region)
        assertEquals(expected, parts.last().region)

        // On the way to the next one, the last stays on screen, and says so.
        held = true
        onMain {
            inspector.step(Direction.Up)
            assertEquals(Outcome.Waiting, inspector.view?.outcome)
            assertEquals(expected, inspector.view?.field?.region)
            // Back where it was, there is nothing to wait for.
            inspector.step(Direction.Down)
            assertEquals(Outcome.Ready, inspector.view?.outcome)
        }
        held = false
    }

    @Test fun comparesTheSamePlaceWithNeutralAndGoesBackToTheSameField() {
        openLargePhoto()
        onMain {
            model.inspect(InspectionMode.Grain, .2f, .8f)
            assertEquals("Simulated grain", inspector.view?.label)
        }
        val film = awaitField()
        assertEquals(Recipe(Look.Daylight).grainy, film.recipe)
        onMain {
            inspector.compare()
            assertEquals("Neutral render", inspector.view?.label)
            assertSame(film, inspector.view?.field) // Until Neutral is ready.
        }
        val neutral = awaitField()
        assertEquals(Recipe(Look.Neutral) to film.region, neutral.recipe to neutral.region)
        onMain {
            inspector.compare()
            assertEquals(Outcome.Ready, inspector.view?.outcome)
            assertSame(film, inspector.view?.field)
            inspector.compare()
            assertSame(neutral, inspector.view?.field)
        }
        assertEquals(2, parts.size)
    }

    /** Or the place would be another one than on the whole scan, which the kit crops. */
    @Test fun looksCloserAtThePhotoAsItsKitCropsIt() {
        openLargePhoto()
        val kit = CameraKit(body = FilmBody.HalfFrame)
        onMain { model.chooseBody(FilmBody.HalfFrame) }
        await { (model.frame?.scan as? Scan.Ready)?.takeIf { it.recipe.kit == kit } }
        onMain { model.inspect(InspectionMode.Grain) }
        val film = awaitField()
        assertEquals(Recipe(Look.Daylight, kit = kit).grainy, film.recipe)
        onMain { inspector.compare() }
        val neutral = awaitField()
        assertEquals(Recipe(Look.Neutral, kit = kit) to film.region, neutral.recipe to neutral.region)
        assertEquals(listOf(film.recipe, neutral.recipe), parts.map { it.recipe })
    }

    @Test fun looksAtTheGrainOfThePhotoOrAtSoftCloudsIfItIsSmooth() {
        openLargePhoto()
        val clouds = Recipe(Look.Daylight, grain = true, texture = GrainTexture.Clouds)
        val crystals = Recipe(Look.Daylight, grain = true, texture = GrainTexture.Crystals)
        assertEquals(clouds, inspectGrain())
        for (recipe in listOf(clouds, crystals)) {
            onMain {
                model.setGrain(true)
                model.setGrainTexture(recipe.texture)
            }
            await { (model.frame?.scan as? Scan.Ready)?.takeIf { it.recipe == recipe } }
            assertEquals(recipe, inspectGrain())
            assertEquals(recipe, onMain { model.frame?.recipe })
        }
        onMain { model.setGrain(false) }
        await { (model.frame?.scan as? Scan.Ready)?.takeIf { it.recipe == Recipe(Look.Daylight) } }
        assertEquals(clouds, inspectGrain())
        assertEquals("The photo itself got grain", Recipe(Look.Daylight), onMain { model.frame?.recipe })
        assertEquals(listOf(clouds, clouds, crystals, clouds), parts.map { it.recipe })
    }

    @Test fun movingWhileComparingShowsNeutralOfTheNewPlace() {
        openLargePhoto()
        onMain { model.inspect(InspectionMode.Grain) }
        awaitField()
        onMain { inspector.compare() }
        var last = awaitField()
        for (move in listOf({ inspector.step(Direction.Right) }, { inspector.moveTo(.2f, .2f) })) {
            val place = onMain {
                move()
                assertEquals(Outcome.Waiting, inspector.view?.outcome)
                assertSame(last, inspector.view?.field)
                inspector.view!!.loupe.region
            }
            assertNotEquals(last.region, place)
            last = awaitField()
            assertEquals(Recipe(Look.Neutral) to place, last.recipe to last.region)
        }
        // The film was only rendered where the comparison began.
        onMain {
            inspector.compare()
            assertEquals(Outcome.Waiting, inspector.view?.outcome)
        }
        val film = awaitField()
        assertEquals(Recipe(Look.Daylight).grainy to last.region, film.recipe to film.region)
        assertEquals(5, parts.size)
    }

    @Test fun choosingTheSameModeAgainLeavesItsRenderAlone() {
        openLargePhoto()
        held = true
        onMain { model.inspect(InspectionMode.Grain) }
        await { parts.firstOrNull() }
        onMain { model.inspect(InspectionMode.Grain, .1f, .1f) }
        held = false
        assertEquals(Region(872, 622, 256, 256), awaitField().region)
        assertEquals(1, parts.size)
    }

    @Test fun aComparisonOfTheWholeFrameEndsWithACloserLook() {
        val scan = openLargePhoto()
        onMain { model.compare() }
        await { (model.frame?.scan as? Scan.Ready)?.takeIf { it.recipe == Recipe(Look.Neutral) } }
        onMain {
            model.inspect(InspectionMode.Grain)
            assertFalse(model.comparing)
            assertSame(scan, model.frame?.scan)
        }
        val field = awaitField()
        assertEquals(Recipe(Look.Daylight).grainy, field.recipe)
        // Nothing was asked of Neutral on the way.
        assertEquals(listOf(Part(field.recipe, field.region)), parts)
    }

    /** The original is as wide as the camera saw it, and the print is cropped. */
    @Test fun aCloserLookFromTheOriginalGoesByTheSizeOfThePrint() {
        val original = openLargePhoto()
        await { model.originalRecipe }
        scanSize = Size(1000, 1500)
        val kit = CameraKit(body = FilmBody.HalfFrame)
        onMain { model.chooseBody(FilmBody.HalfFrame) }
        await { (model.frame?.scan as? Scan.Ready)?.takeIf { it.recipe.kit == kit } }
        scanSize = Size(original.width, original.height)
        onMain { model.compareOriginal() }
        await { (model.frame?.scan as? Scan.Ready)?.takeIf { it.recipe == original.recipe } }
        onMain { model.inspect(InspectionMode.Detail, .5f, .5f) }
        val field = awaitField()
        assertEquals(original.recipe.copy(kit = kit), field.recipe)
        assertEquals(Region(500 - 256, 750 - 256, 512, 512), field.region)
    }

    @Test fun aCloserLookWaitsForAFilmThatWasNeverFinished() {
        scanSize = Size(2000, 1500)
        model = darkroom(developPart = ::renderPart)
        val original = capture("CAM_1_1.dng")
        val entry = awaitStage(1, Stage.Waiting)
        stuck = original
        onMain { model.open(entry) }
        await { model.frame }
        onMain { model.compare() }
        stuck = null
        await { (model.frame?.scan as? Scan.Ready)?.takeIf { it.recipe == Recipe(Look.Neutral) } }
        onMain {
            model.inspect(InspectionMode.Grain)
            assertFalse(model.comparing)
            // Neutral is there to find the way by, until the film is.
            assertSame(model.frame?.shown?.preview, inspector.view?.overview)
            assertEquals(Outcome.Waiting, inspector.view?.outcome)
        }
        val field = awaitField()
        assertEquals(Recipe(Look.Daylight).grainy, field.recipe)
        assertEquals(listOf(Part(field.recipe, field.region)), parts)
        assertEquals(Recipe(), onMain { (model.frame?.scan as Scan.Ready).recipe })
    }

    /** The render of the whole frame never ends by itself here, so parts only come if it makes way for them. */
    @Test fun aCloserLookHoldsUpTheGrainOfTheWholeFrameUntilTheUserIsBack() {
        val smooth = openLargePhoto()
        stuck = File(originals, "CAM_1_1.dng")
        val grainy = Recipe(Look.Daylight).grainy
        onMain { model.setGrain(true) }
        for ((index, mode) in listOf(InspectionMode.Grain, InspectionMode.Detail).withIndex()) {
            await { paces.getOrNull(1 + index) }.onProgress(1, 4)
            await { (model.frame?.scan as? Scan.Developing)?.progress }
            onMain {
                model.inspect(mode)
                assertEquals(Outcome.Waiting, inspector.view?.outcome)
                assertSame(smooth.preview, inspector.view?.overview)
            }
            assertEquals(grainy, awaitField().recipe)
            // Each step goes before the whole frame too.
            val next = onMain {
                inspector.step(Direction.Right)
                inspector.view!!.loupe.region
            }
            assertEquals(next, awaitField().region)
            onMain {
                assertEquals(grainy, model.frame?.recipe)
                assertSame(smooth, model.frame?.shown)
                assertNull((model.frame?.scan as Scan.Developing).progress)
            }
            assertEquals(2 + index, paces.size)
            onMain { model.inspect(InspectionMode.Frame) }
        }
        await { paces.getOrNull(3) }
        stuck = null
        assertEquals(grainy, await { model.frame?.scan as? Scan.Ready }.recipe)
        assertEquals(4, paces.size)
        await { frame(1)?.takeIf { it.recipe == grainy.format() && it.scan?.recipe == it.recipe } }
    }

    /** Neither a pause nor another look lets the whole frame go first. */
    @Test fun theWholeFrameWaitsForAsLongAsTheMicroscopeIsOpen() {
        openLargePhoto()
        show()
        val silver = Recipe(Look.Silver).grainy
        stuck = File(originals, "CAM_1_1.dng")
        onMain {
            model.setGrain(true)
            model.inspect(InspectionMode.Grain)
        }
        awaitField()
        val before = paces.size
        onMain {
            model.setVisible(false)
            model.setVisible(true)
            model.choose(Look.Silver)
            assertEquals(silver, model.frame?.recipe)
        }
        assertEquals(silver, awaitField().recipe)
        SystemClock.sleep(300) // Long enough to start, if it was going to.
        assertEquals(before, paces.size)
        assertEquals(silver, onMain { model.frame?.recipe })
        stuck = null
        onMain { model.inspect(InspectionMode.Frame) }
        assertEquals(silver, await { model.frame?.scan as? Scan.Ready }.recipe)
    }

    /** What the photo starts with is what it keeps. */
    @Test fun aCloserLookAtANewPhotoLeavesItAsShot() {
        scanSize = Size(2000, 1500)
        model = darkroom(developPart = ::renderPart)
        val taken = Recipe.starting()
        capture("CAM_1_1.dng", taken)
        val scan = openPhoto(awaitStage(1, Stage.Waiting))
        assertEquals(taken, scan.recipe)
        for (mode in listOf(InspectionMode.Grain, InspectionMode.Detail)) {
            onMain { model.inspect(mode) }
            assertEquals(taken, awaitField().recipe)
        }
        onMain { model.inspect(InspectionMode.Frame) }
        assertSame(scan, onMain { model.frame?.scan })
        assertEquals("As shot", printStatus(scan.recipe, await { model.originalRecipe }))
        assertEquals(1, renders.get())
    }

    /** Neutral is all there is to look at, as the film was only ever asked for with grain. */
    @Test fun aCloserLookFromAComparisonDoesNotWaitForGrain() {
        scanSize = Size(2000, 1500)
        val begun = CopyOnWriteArrayList<Recipe>()
        model = darkroom(
            develop = { _, recipe, checkActive ->
                begun += recipe
                while (recipe.grain || recipe.film && held) {
                    checkActive()
                    SystemClock.sleep(10)
                }
                photo(scanSize.width, scanSize.height)
            },
            developPart = { file, recipe, region, _ -> renderPart(file, recipe, region) {} },
        )
        capture("CAM_1_1.dng")
        val entry = awaitStage(1, Stage.Waiting)
        held = true
        onMain { model.open(entry) }
        await { model.frame }
        onMain {
            model.setGrain(true)
            model.compare()
        }
        await { (model.frame?.scan as? Scan.Ready)?.takeIf { it.recipe == Recipe(Look.Neutral) } }
        onMain {
            model.inspect(InspectionMode.Grain)
            assertFalse(model.comparing)
            assertEquals(Recipe().grainy, model.frame?.recipe)
            assertTrue(model.frame?.scan is Scan.Developing)
            // It stays on screen, to find the way by.
            assertEquals(Recipe(Look.Neutral), model.frame?.shown?.recipe)
        }
        val before = begun.size
        held = false
        assertEquals(Recipe().grainy, awaitField().recipe)
        assertEquals(before, begun.size)
        onMain { model.inspect(InspectionMode.Frame) }
        await { begun.getOrNull(before) }
        assertEquals(Recipe().grainy, begun.last())
    }

    @Test fun leavingTheAppStopsAPartUntilItIsBack() {
        openLargePhoto()
        held = true
        onMain { model.inspect(InspectionMode.Grain) }
        await { parts.firstOrNull() }
        onMain { model.setVisible(false) }
        held = false
        onMain { inspector.step(Direction.Right) } // Nor does anything else begin.
        SystemClock.sleep(300) // Long enough to be done, if it was going to.
        assertEquals(Outcome.Waiting, onMain { inspector.view?.outcome })
        assertEquals(1, parts.size)

        show()
        assertEquals(onMain { inspector.view!!.loupe.region }, awaitField().region)
        assertEquals(2, parts.size)
    }

    @Test fun aWarmPhoneIsToldApartFromABrokenFile() {
        openLargePhoto()
        show()
        onMain {
            phone.thermalStatus = THERMAL_STATUS_SEVERE // The gate only knows once it looks.
            model.inspect(InspectionMode.Grain)
        }
        val failure = awaitFailure()
        assertTrue(failure.reason, failure.canRetry && "too warm" in failure.reason)
        assertTrue(parts.isEmpty())

        onMain {
            phone.thermalStatus = THERMAL_STATUS_NONE
            model.onMemoryPressure()
            phone.uptime += COOLING_MS
            inspector.retry()
        }
        awaitField()
        assertEquals(listOf(COOL_THREADS), partPaces.map { it.threads })
    }

    @Test fun aPhotoThatFailsLeavesTheMicroscopeUntilItIsDeveloped() {
        openLargePhoto()
        onMain { model.inspect(InspectionMode.Grain, .2f, .8f) }
        val before = awaitField()
        failure = IOException()
        onMain {
            model.choose(Look.Silver)
            assertEquals(Outcome.Waiting, inspector.view?.outcome)
        }
        await { model.frame?.scan as? Scan.Failed }
        assertNull(onMain { inspector.view }) // The frame shows the failure, and how to go on.

        failure = null
        onMain { model.frame!!.let { model.develop(it.negative, it.recipe) } }
        val after = awaitField()
        assertEquals(Recipe(Look.Silver).grainy to before.region, after.recipe to after.region)
        assertEquals(2, parts.size)
    }

    @Test fun anotherRecipeShowsTheSamePlace() {
        openLargePhoto()
        onMain { model.inspect(InspectionMode.Grain, .2f, .8f) }
        val daylight = awaitField()
        onMain { model.choose(Look.Silver) }
        val silver = awaitField()
        assertEquals(Recipe(Look.Silver).grainy to daylight.region, silver.recipe to silver.region)
        // The photo itself still has none.
        assertEquals(Recipe(Look.Silver), onMain { model.frame?.recipe })

        onMain { model.inspect(InspectionMode.Detail) }
        assertEquals(Recipe(Look.Silver), awaitField().recipe)
    }

    @Test fun explainsThatAPhotoHasNoOriginal() {
        scanSize = Size(2000, 1500)
        val made = developed()
        closeDarkrooms()
        assertTrue(made.original.delete())
        startQueue()
        model = darkroom(developPart = ::renderPart)
        val scan = openPhoto(await { frame(1)?.takeIf { it.originalMissing } })
        for (mode in listOf(InspectionMode.Detail, InspectionMode.Grain)) {
            onMain { model.inspect(mode) }
            val failure = awaitFailure()
            assertEquals("${mode.name} view isn't available for this photo.", failure.title)
            assertTrue(failure.reason, "no longer on this phone" in failure.reason)
        }
        assertStillThere(scan)
        assertTrue(parts.isEmpty())
    }

    @Test fun explainsThatATinyPhotoHasNoGrain() {
        model = darkroom(developPart = ::renderPart)
        capture("CAM_1_1.dng")
        val scan = openPhoto(awaitStage(1, Stage.Waiting))
        onMain { model.inspect(InspectionMode.Grain) }
        val failure = awaitFailure()
        assertEquals("Grain view isn't available for this photo.", failure.title)
        assertTrue(failure.reason, "120 × 80" in failure.reason && "1000" in failure.reason)
        assertFalse(failure.canRetry)
        assertTrue(parts.isEmpty())

        onMain { model.inspect(InspectionMode.Detail) }
        assertEquals(Region(0, 0, 120, 80), awaitField().region)
        assertStillThere(scan)
    }

    @Test fun explainsThatNeutralHasNoGrain() {
        openLargePhoto()
        onMain { model.choose(Look.Neutral) }
        await { model.frame?.scan as? Scan.Ready }
        onMain { model.inspect(InspectionMode.Grain) }
        val failure = awaitFailure()
        assertTrue(failure.reason, "isn't film" in failure.reason)
        onMain { model.inspect(InspectionMode.Detail) }
        assertEquals(Recipe(Look.Neutral), awaitField().recipe)
        assertFalse(onMain { inspector.view!!.comparable })
    }

    @Test fun recoversFromAPartThatFails() {
        openLargePhoto()
        for ((thrown, reason) in listOf(OutOfMemoryError() to "free memory", IOException() to "couldn't be read")) {
            partFailure = thrown
            onMain { model.inspect(InspectionMode.Detail) }
            val failure = awaitFailure()
            assertTrue(failure.reason, failure.canRetry && reason in failure.reason)
            partFailure = null
            onMain { inspector.retry() }
            awaitField()
            onMain { model.inspect(InspectionMode.Frame) }
        }
        // What the engine says about a photo is for the user, and won't change.
        partFailure = IllegalArgumentException("The DNG has no ColorMatrix1.")
        onMain { model.inspect(InspectionMode.Detail) }
        val refusal = awaitFailure()
        assertEquals("The DNG has no ColorMatrix1.", refusal.reason)
        assertFalse(refusal.canRetry)
    }

    @Test fun aDeletionWaitsForTheInspection() {
        val gate = Gate()
        val saved = SavedStateHandle()
        scanSize = Size(2000, 1500)
        // Deaf to a cancellation, like the engine between two checks.
        model = darkroom(saved, developPart = { file, recipe, region, _ ->
            gate.pass()
            renderPart(file, recipe, region) {} // It also checks that the file is still there.
        })
        val original = capture("CAM_1_1.dng")
        openPhoto(awaitStage(1, Stage.Waiting))
        try {
            onMain { model.inspect(InspectionMode.Grain) }
            gate.awaitArrival()
            onMain {
                assertNotNull(saved.get<String>("loupe"))
                model.deleteFrame(frame(1)!!)
                assertNull(inspector.view)
                assertNull(saved.get<String>("loupe"))
            }
            SystemClock.sleep(300)
            assertTrue(original.exists())
            assertEquals(Task.Delete, onMain { model.status })
        } finally {
            gate.open()
        }
        val notice = await { model.status as? Notice }
        assertFalse(notice.text, notice.failed)
        assertFalse(original.exists())
        assertEquals(1, parts.size)
        assertNull(onMain { inspector.view })
    }

    @Test fun leavingForgetsThePlace() {
        val saved = SavedStateHandle()
        openLargePhoto(saved)
        capture("CAM_2_1.dng")
        val second = awaitStage(2, Stage.Waiting)
        val ways = listOf<() -> Unit>(
            { model.inspect(InspectionMode.Frame) },
            { model.develop(second.negative, Recipe()) },
            { model.closeFrame() },
        )
        for (leave in ways) {
            onMain { model.inspect(InspectionMode.Grain, .1f, .1f) }
            awaitField()
            onMain {
                leave()
                assertNull(inspector.view)
            }
            if (onMain { model.frame } != null) await { model.frame?.scan as? Scan.Ready }
            assertNull(onMain { inspector.view })
            assertEquals(emptyList<String>(), onMain { saved.keys().filter { it == "loupe" } })
        }
    }

    private fun openLargePhoto(saved: SavedStateHandle = SavedStateHandle()): Scan.Ready {
        scanSize = Size(2000, 1500)
        model = darkroom(saved, developPart = ::renderPart)
        capture("CAM_1_1.dng")
        return openPhoto(awaitStage(1, Stage.Waiting))
    }

    private fun openPhoto(entry: QueueFrame): Scan.Ready {
        onMain { model.open(entry) }
        return await { model.frame?.takeIf { it.negative == entry.negative }?.scan as? Scan.Ready }
    }

    /** Looks at the grain and goes back to the whole frame. Returns the recipe of what there was to see. */
    private fun inspectGrain(): Recipe {
        onMain { model.inspect(InspectionMode.Grain) }
        return awaitField().recipe.also { onMain { model.inspect(InspectionMode.Frame) } }
    }

    private fun awaitField(): Field = await { inspector.view?.takeIf { it.outcome == Outcome.Ready }?.field }

    private fun awaitFailure(): Outcome.Failed = await { inspector.view?.outcome as? Outcome.Failed }

    /** Goes back to the whole frame, and expects the [scan] that was there before. */
    private fun assertStillThere(scan: Scan.Ready) = onMain {
        assertSame(scan, model.frame?.scan)
        model.inspect(InspectionMode.Frame)
        assertNull(inspector.view)
        assertSame(scan, model.frame?.shown)
    }

    private fun assertSamePixels(expected: ImageBitmap, actual: ImageBitmap) =
        assertTrue("Other pixels", expected.asAndroidBitmap().sameAs(actual.asAndroidBitmap()))
}
