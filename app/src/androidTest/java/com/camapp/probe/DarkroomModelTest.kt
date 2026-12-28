package com.camapp.probe

import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.MediaStore.Images.Media
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.SavedStateHandle
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.ChartDng
import com.camapp.probe.render.GrainTexture
import com.camapp.probe.render.Look
import com.camapp.probe.render.NeutralRenderer
import com.camapp.probe.render.Tag
import com.camapp.probe.render.longs
import java.io.File
import java.io.OutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/**
 * Takes synthetic DNGs through a darkroom of their own, and through the real engine. The app's real originals
 * are out of reach. The darkroom never becomes visible, so its queue develops nothing. DarkroomQueueTest
 * covers that.
 */
internal class DarkroomModelTest : QueuedDarkroom() {
    /** What Android keeps through process death. */
    private val saved = SavedStateHandle()
    private val source by lazy { File(folder.root, "picked file without a useful name") }

    private val tuned = Adjustments(stops = 1f, kelvin = 5000, glow = .5f, lift = -.5f)

    /** Gallery is shared, but these names are unique to this test's files. Nothing may be on its way there still. */
    @After fun removeFromGallery() {
        closeDarkrooms()
        for (negative in Negatives(originals).list()) {
            val names = Look.entries.flatMap { look ->
                listOf(Recipe.of(look, false), Recipe.of(look, true), Recipe.of(look, false, tuned))
            }.map { jpegName(negative, it) }
            // All at once, as Gallery takes a moment for each request.
            val anyName = names.joinToString(prefix = "${Media.DISPLAY_NAME} IN (", postfix = ")") { "?" }
            app.contentResolver.delete(photos, anyName, names.toTypedArray())
        }
    }

    @Test fun importsDevelopsAndExports() {
        val dng = ChartDng.encode(orientation = 6)
        val negative = importNegative(dng)
        onMain { model.develop(negative) }
        val scan = awaitScan(Recipe(Look.Daylight, grain = false))
        assertEquals(ChartDng.CROP_HEIGHT to ChartDng.CROP_WIDTH, scan.width to scan.height)
        assertEquals(scan.width to scan.height, scan.preview.width to scan.preview.height)

        onMain { model.saveJpeg(negative, scan) }
        assertSucceeded()
        val jpeg = publishedJpeg("${negative.file.nameWithoutExtension}_Daylight.jpg")
        assertArrayEquals(scan.jpeg, jpeg)
        val picture = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        assertEquals(scan.width to scan.height, picture.width to picture.height)

        // A longer file at the destination must not leave its tail behind the exported DNG.
        source.writeBytes(ByteArray(dng.size * 2))
        onMain { model.exportOriginal(negative, Uri.fromFile(source)) }
        assertSucceeded()
        assertArrayEquals(dng, source.readBytes())
        assertArrayEquals(dng, negative.file.readBytes())
    }

    @Test fun reopensTheFrameAfterProcessDeath() {
        val negative = openNegative()

        val restored = realDarkroom()
        assertEquals(negative, await { restored.frame?.negative })

        onMain { model.closeFrame() }
        val empty = realDarkroom()
        SystemClock.sleep(300) // Long enough to find a frame, if any was still saved.
        assertNull(onMain { empty.frame })
    }

    @Test fun developsEachLook() {
        val negative = openNegative()
        for (look in Look.entries) {
            onMain {
                model.choose(look)
                model.confirmReplacement() // Only Black Sun asks before it is left.
            }
            val scan = awaitScan(Recipe(look))
            assertArrayEquals("$look", render(negative, Recipe(look)), scan.jpeg)
        }
    }

    @Test fun rapidSwitchingEndsOnTheLastLook() {
        val negative = openNegative()
        awaitScan(Recipe())
        onMain {
            model.choose(Look.Midnight)
            SystemClock.sleep(300) // Long enough to finish, with the result waiting for this thread.
            model.choose(Look.Neutral)
            model.choose(Look.Silver)
            // Until Silver is ready, what is on screen still says that it is Daylight.
            assertTrue(model.frame?.scan is Scan.Developing)
            assertEquals(Recipe(Look.Silver), model.frame?.recipe)
            assertEquals(Recipe(Look.Daylight), model.frame?.finished?.recipe)
        }
        val scan = await {
            assertNotEquals(Look.Midnight, model.frame?.finished?.recipe?.look)
            model.frame?.scan as? Scan.Ready
        }
        assertEquals(Recipe(Look.Silver), scan.recipe)
        assertArrayEquals(render(negative, Recipe(Look.Silver)), scan.jpeg)
    }

    @Test fun goingBackToTheFinishedLookDropsTheOneInProgress() {
        openNegative()
        val daylight = awaitScan(Recipe())
        onMain {
            model.choose(Look.Midnight)
            SystemClock.sleep(300)
            model.choose(Look.Daylight)
            assertSame(daylight, model.frame?.scan)
        }
        instrumentation.waitForIdleSync()
        assertSame(daylight, onMain { model.frame?.scan })
        onMain {
            model.choose(Look.Daylight) // Already chosen, so nothing starts over.
            assertSame(daylight, model.frame?.scan)
        }
    }

    @Test fun processDeathKeepsEvenWhatHasNotComeOutYet() {
        openNegative()
        onMain {
            model.choose(Look.Silver)
            model.adjust(tuned)
            model.setGrain(true)
        }

        val restored = realDarkroom()
        assertEquals(Recipe(Look.Silver, adjustments = tuned).grainy, await { restored.frame?.recipe })
    }

    @Test fun processDeathKeepsTheTextureOfTheGrain() {
        openNegative()
        for (texture in GrainTexture.entries) {
            val recipe = Recipe(Look.Silver, grain = true, texture = texture)
            onMain {
                model.setGrain(true)
                model.setGrainTexture(texture)
                model.choose(Look.Silver)
                assertEquals(recipe, model.frame?.recipe)
            }
            val restored = realDarkroom()
            assertEquals(recipe, await { restored.frame?.recipe })
        }
    }

    @Test fun grainStartsWithSoftCloudsWheneverItIsTurnedOn() {
        openNegative()
        val clouds = Recipe(grain = true, texture = GrainTexture.Clouds)
        val crystals = Recipe(grain = true, texture = GrainTexture.Crystals)
        onMain {
            model.setGrainTexture(GrainTexture.Clouds) // Does nothing without grain.
            assertEquals(Recipe(), model.frame?.recipe)
            model.setGrain(true)
            assertEquals(clouds, model.frame?.recipe)
            model.setGrainTexture(GrainTexture.Crystals)
            assertEquals(crystals, model.frame?.recipe)
            model.setGrain(true) // Already on, so it stays as it is.
            assertEquals(crystals, model.frame?.recipe)
            model.setGrain(false)
            assertEquals(Recipe(), model.frame?.recipe)
            model.setGrain(true)
            assertEquals(clouds, model.frame?.recipe)
        }
    }

    @Test fun aPhotoReopensAsItLastCameOut() {
        val negative = openNegative()
        onMain {
            model.choose(Look.Silver)
            model.adjust(tuned)
        }
        val silver = awaitScan(Recipe(Look.Silver, adjustments = tuned))
        assertArrayEquals(render(negative, silver.recipe), silver.jpeg)
        // One recipe that fails, as the chart is too small for grain, and one that never finishes.
        onMain { model.setGrain(true) }
        await { model.frame?.scan as? Scan.Failed }
        onMain {
            model.choose(Look.Midnight)
            model.closeFrame()
            model.develop(negative)
        }
        assertArrayEquals(silver.jpeg, awaitScan(silver.recipe).jpeg)

        restart()
        onMain { model.develop(negative) }
        awaitScan(silver.recipe)
    }

    @Test fun theBalanceOfTheCameraStaysWithThePhotoUntilItIsReset() {
        val asShot = Adjustments(kelvin = Adjustments.AS_SHOT_BALANCE)
        val negative = importNegative(ChartDng.encode(orientation = 1, neutral = ChartDng.GREENISH))
        onMain { model.develop(negative) }
        val plain = awaitScan(Recipe())
        onMain { model.adjust(asShot) }
        val film = awaitScan(Recipe(adjustments = asShot))
        assertArrayEquals(render(negative, film.recipe), film.jpeg)
        assertFalse("Nothing changed", film.jpeg.contentEquals(plain.jpeg))

        onMain {
            model.adjust(asShot) // Already so, and nothing starts over.
            assertSame(film, model.frame?.scan)
            model.compare()
        }
        awaitScan(Recipe(Look.Neutral))
        onMain {
            model.compare()
            assertSame(film, model.frame?.scan)
            model.choose(Look.Silver)
        }
        val silver = awaitScan(Recipe(Look.Silver, adjustments = asShot))

        val restored = realDarkroom()
        assertEquals(silver.recipe, await { restored.frame?.recipe })
        restart()
        onMain { model.develop(negative) }
        assertArrayEquals(silver.jpeg, awaitScan(silver.recipe).jpeg)

        onMain {
            model.resetAdjustments()
            model.choose(Look.Daylight)
        }
        assertArrayEquals(plain.jpeg, awaitScan(Recipe()).jpeg)
    }

    /** The picker no longer has it, but nothing else may treat such a photo differently. */
    @Test fun aPhotoSavedInBlackSunStaysInIt() {
        val negative = importNegative(ChartDng.encode(orientation = 1))
        requeue(Recipe(Look.BlackSun))
        onMain { model.develop(negative) }
        val film = awaitScan(Recipe(Look.BlackSun))
        assertArrayEquals(render(negative, film.recipe), film.jpeg)

        onMain { model.compare() }
        awaitScan(Recipe(Look.Neutral))
        onMain {
            model.compare()
            assertSame(film, model.frame?.scan)
            model.adjust(tuned)
        }
        val adjusted = awaitScan(Recipe(Look.BlackSun, adjustments = tuned))
        onMain { model.saveJpeg(negative, adjusted) }
        assertSucceeded()
        val name = "${negative.file.nameWithoutExtension}_Black Sun_Adjusted.jpg"
        assertArrayEquals(adjusted.jpeg, publishedJpeg(name))

        await { (queuedRecipe() == adjusted.recipe.format()).takeIf { it } }
        restart()
        onMain { model.develop(negative) }
        assertArrayEquals(adjusted.jpeg, awaitScan(adjusted.recipe).jpeg)
    }

    @Test fun eachPhotoHasItsOwnRecipe() {
        val first = openNegative()
        onMain { model.choose(Look.Silver) }
        awaitScan(Recipe(Look.Silver))
        onMain { model.closeFrame() }

        openNegative()
        awaitScan(Recipe())
        onMain { model.closeFrame() }

        onMain { model.develop(first) }
        awaitScan(Recipe(Look.Silver))
    }

    @Test fun closingBeforeAPhotoOpensKeepsItClosed() {
        val negative = importNegative(ChartDng.encode(orientation = 1))
        onMain {
            model.develop(negative)
            model.closeFrame()
        }
        SystemClock.sleep(300)
        assertNull(onMain { model.frame })
    }

    @Test fun leavingBeforeARestoredPhotoOpensForgetsIt() {
        openNegative()
        val restored = realDarkroom(atOnce = { closeFrame() })
        val next = realDarkroom()
        SystemClock.sleep(300)
        assertTrue(onMain { listOf(restored, next).all { it.frame == null } })
        assertNull(onMain { next.status })
    }

    @Test fun grainAndAdjustmentsStayBetweenFilmsButNotThroughNeutral() {
        openNegative()
        onMain {
            model.setGrain(true)
            model.adjust(tuned)
            model.choose(Look.Midnight)
            assertEquals(Recipe(Look.Midnight, adjustments = tuned).grainy, model.frame?.recipe)
            model.resetAdjustments()
            assertEquals(Recipe(Look.Midnight).grainy, model.frame?.recipe)

            model.adjust(tuned)
            model.choose(Look.Neutral)
            model.setGrain(true)
            model.adjust(tuned)
            assertEquals(Recipe(Look.Neutral), model.frame?.recipe)
            model.choose(Look.Midnight)
            assertEquals(Recipe(Look.Midnight), model.frame?.recipe)
        }
    }

    @Test fun comparesTheFilmWithNeutralAndGoesBackToTheSameScan() {
        val negative = openNegative()
        onMain { model.adjust(tuned) }
        val film = awaitScan(Recipe(adjustments = tuned))
        onMain {
            model.compare()
            assertTrue(model.comparing)
            assertEquals(film.recipe, model.compared) // What the controls keep showing.
            // Until Neutral is ready, what is on screen still says that it is the film.
            assertEquals(Recipe(Look.Neutral), model.frame?.recipe)
            assertSame(film, model.frame?.finished)
        }
        val neutral = awaitScan(Recipe(Look.Neutral))
        assertArrayEquals(render(negative, Recipe(Look.Neutral)), neutral.jpeg)
        onMain {
            model.compare()
            assertFalse(model.comparing)
            assertNull(model.compared)
            assertSame(film, model.frame?.scan)
            model.compare() // The second time, Neutral is already there.
            assertSame(neutral, model.frame?.scan)
        }

        // Neither Android nor the photo remembers a comparison.
        val restored = realDarkroom()
        assertEquals(film.recipe, await { restored.frame?.recipe })
        assertFalse(onMain { restored.comparing })
        restart()
        onMain { model.develop(negative) }
        awaitScan(film.recipe)
    }

    @Test fun comparingAnUnfinishedFilmStartsItOver() {
        openNegative()
        awaitScan(Recipe())
        onMain {
            model.choose(Look.Silver)
            model.compare()
        }
        awaitScan(Recipe(Look.Neutral))
        onMain {
            model.compare()
            assertTrue(model.frame?.scan is Scan.Developing)
        }
        awaitScan(Recipe(Look.Silver))
    }

    @Test fun aChangeDuringAComparisonAppliesToTheFilm() {
        openNegative()
        onMain {
            model.adjust(tuned)
            model.compare()
            model.choose(Look.Silver)
            assertFalse(model.comparing)
            assertEquals(Recipe(Look.Silver, adjustments = tuned), model.frame?.recipe)

            model.compare()
            model.resetAdjustments()
            assertFalse(model.comparing)
            assertEquals(Recipe(Look.Silver), model.frame?.recipe)
        }
    }

    @Test fun choosingNeutralDuringAComparisonKeepsIt() {
        val negative = openNegative()
        awaitScan(Recipe())
        onMain { model.compare() }
        val neutral = awaitScan(Recipe(Look.Neutral))
        onMain {
            model.choose(Look.Neutral)
            assertFalse(model.comparing)
            assertSame(neutral, model.frame?.scan)
            model.compare() // There is no film to compare with any more.
            assertFalse(model.comparing)

            model.closeFrame()
            model.develop(negative)
        }
        awaitScan(Recipe(Look.Neutral))
    }

    @Test fun choosingNeutralDuringAComparisonDoesNotStartItOver() {
        val negative = openNegative()
        onMain {
            model.compare()
            val developing = model.frame
            assertTrue(developing?.scan is Scan.Developing)
            model.choose(Look.Neutral)
            assertFalse(model.comparing)
            assertSame(developing, model.frame)
        }
        awaitScan(Recipe(Look.Neutral))

        // It is no longer a comparison, so both Android and the photo remember it.
        val restored = realDarkroom()
        assertEquals(Recipe(Look.Neutral), await { restored.frame?.recipe })
        restart()
        onMain { model.develop(negative) }
        awaitScan(Recipe(Look.Neutral))

        onMain {
            model.choose(Look.Silver)
            model.compare() // Neutral is already there.
            val ready = model.frame
            assertTrue(ready?.scan is Scan.Ready)
            model.choose(Look.Neutral)
            assertFalse(model.comparing)
            assertSame(ready, model.frame)
        }
    }

    @Test fun choosingNeutralAfterItFailedInAComparisonTriesItAgain() {
        val negative = openNegative()
        awaitScan(Recipe())
        val dng = negative.file.readBytes()
        assertTrue(negative.file.delete())
        onMain { model.compare() }
        await { model.frame?.scan as? Scan.Failed }

        negative.file.writeBytes(dng)
        onMain {
            model.choose(Look.Neutral)
            assertFalse(model.comparing)
        }
        awaitScan(Recipe(Look.Neutral))
    }

    @Test fun aChangeDuringAComparisonDoesNotRenderTheOldFilmAgain() {
        val negative = openNegative()
        val unfinished = Recipe(Look.Midnight)
        val changes = mapOf<Recipe, () -> Unit>(
            Recipe(Look.Silver) to { model.choose(Look.Silver) },
            unfinished.grainy to { model.setGrain(true) },
            unfinished.copy(adjustments = tuned) to { model.adjust(tuned) },
        )
        for ((changed, change) in changes) onMain {
            model.develop(negative, unfinished)
            model.compare()
            // Every render first puts its recipe in the frame, even one that is dropped right away.
            val recipes = mutableSetOf<Recipe?>()
            Snapshot.observe(writeObserver = { recipes += model.frame?.recipe }) { change() }
            assertEquals(setOf(Recipe(Look.Neutral), changed), recipes)
            assertTrue(model.frame?.scan is Scan.Developing)
            assertFalse(model.comparing)
        }
    }

    @Test fun turningFailedGrainOffDuringAComparisonBringsBackTheSmoothScan() {
        openNegative()
        val smooth = awaitScan(Recipe())
        onMain { model.setGrain(true) } // The chart is too small for it.
        await { model.frame?.scan as? Scan.Failed }
        onMain { model.compare() }
        awaitScan(Recipe(Look.Neutral))
        onMain {
            model.setGrain(false)
            assertFalse(model.comparing)
            assertSame(smooth, model.frame?.scan)
        }
    }

    @Test fun aFailedComparisonCanBeTriedAgainAndLeft() {
        val negative = openNegative()
        val film = awaitScan(Recipe())
        val dng = negative.file.readBytes()
        assertTrue(negative.file.delete())
        onMain { model.compare() }
        await { model.frame?.scan as? Scan.Failed }

        negative.file.writeBytes(dng)
        onMain {
            model.develop(negative, model.frame!!.recipe)
            assertTrue(model.comparing)
        }
        awaitScan(Recipe(Look.Neutral))
        onMain {
            model.compare()
            assertSame(film, model.frame?.scan)
        }
    }

    @Test fun saysWhenARecipeCannotBeRemembered() {
        openNegative()
        awaitScan(Recipe())
        breakRecipes()
        onMain { model.choose(Look.Silver) }
        awaitScan(Recipe(Look.Silver))
        val notice = await { model.unremembered }
        assertTrue(notice.text, notice.failed)
    }

    @Test fun aRunningExportDoesNotHideThatARecipeCannotBeRemembered() {
        breakRecipes()
        val gate = Gate()
        model = realDarkroom { target ->
            gate.pass()
            app.contentResolver.openOutputStream(target, "wt")
        }
        val negative = importNegative(ChartDng.encode(orientation = 1))
        try {
            onMain {
                model.develop(negative, Recipe(Look.Silver))
                model.exportOriginal(negative, Uri.fromFile(folder.newFile()))
            }
            val notice = await { model.unremembered }
            assertTrue(onMain { model.busy })
            gate.open()
            assertSucceeded()
            assertSame(notice, onMain { model.unremembered })
        } finally {
            gate.open()
        }
    }

    @Test fun aRecipeThatIsRememberedAfterAllClearsTheFailure() {
        breakRecipes()
        openNegative()
        onMain { model.choose(Look.Silver) }
        awaitScan(Recipe(Look.Silver))
        await { model.unremembered }

        repairRecipes()
        onMain { model.choose(Look.Midnight) }
        awaitScan(Recipe(Look.Midnight))
        await { (model.unremembered == null).takeIf { it } }
        assertEquals(Recipe(Look.Midnight).format(), queuedRecipe())
    }

    @Test fun aFailureToRememberDoesNotOutliveItsFrame() {
        breakRecipes()
        val negative = openNegative()
        onMain { model.choose(Look.Silver) }
        awaitScan(Recipe(Look.Silver))
        await { model.unremembered }
        onMain { model.compare() }
        awaitScan(Recipe(Look.Neutral))
        onMain {
            model.choose(Look.Neutral) // Already there, so this only has to be remembered.
            SystemClock.sleep(300) // Long enough to fail, with the result waiting for this thread.
            model.closeFrame()
            assertNull(model.unremembered)
        }
        instrumentation.waitForIdleSync()
        assertNull(onMain { model.unremembered ?: model.status })

        repairRecipes()
        onMain { model.develop(negative) }
        awaitScan(Recipe())
        assertNull(onMain { model.unremembered ?: model.status })
    }

    @Test fun aComparisonDoesNotSaveTheRecipeAgain() {
        openNegative()
        onMain { model.choose(Look.Silver) }
        val film = awaitScan(Recipe(Look.Silver))
        await { (queuedRecipe() == film.recipe.format()).takeIf { it } }
        requeue(Recipe(Look.Midnight)) // Behind the back of the darkroom, so that another save would show.
        onMain { model.compare() }
        awaitScan(Recipe(Look.Neutral))
        onMain {
            model.compare()
            assertSame(film, model.frame?.scan)
        }
        SystemClock.sleep(300) // Long enough to write it, if it was going to be.
        assertEquals(Recipe(Look.Midnight).format(), queuedRecipe())

        onMain { model.choose(Look.Daylight) }
        awaitScan(Recipe())
        await { (queuedRecipe() == Recipe().format()).takeIf { it } }
    }

    /** The chart is far smaller than grain needs. */
    @Test fun recoversFromAPhotoTooSmallForGrain() {
        val negative = openNegative()
        val original = negative.file.readBytes()
        val smooth = awaitScan(Recipe())
        onMain { model.setGrain(true) }
        val failure = await { model.frame?.scan as? Scan.Failed }
        assertTrue(failure.reason, "1000 pixels" in failure.reason)
        assertArrayEquals(original, negative.file.readBytes())

        // Trying the same again is allowed, and refused again.
        onMain {
            model.develop(negative, model.frame!!.recipe)
            assertTrue(model.frame?.scan is Scan.Developing)
        }
        await { model.frame?.scan as? Scan.Failed }

        onMain {
            model.develop(negative, model.frame!!.recipe.simpler!!)
            assertSame(smooth, model.frame?.scan)
        }
    }

    @Test fun turningGrainOffWhileItDevelopsFreesTheDarkroom() {
        // Just wide enough for grain, and no taller than it has to be.
        val negative = importNegative(ChartDng.encode(orientation = 1, across = 13))
        onMain { model.develop(negative) }
        await { model.frame }
        onMain { model.setGrain(false) }
        val smooth = awaitScan(Recipe())
        onMain {
            model.setGrain(true)
            // Long enough to start. If it even finishes, the result is still waiting for this thread.
            SystemClock.sleep(300)
            model.setGrain(false)
            assertSame(smooth, model.frame?.scan)
            model.choose(Look.Silver)
        }
        // Renders take turns, so this one only comes if the grain has stopped.
        awaitScan(Recipe(Look.Silver))
    }

    @Test fun fallsBackToNeutralWhenAPhotoCannotGoOnFilm() {
        val negative = register("no film.dng", ChartDng.encode(orientation = 1) { remove(Tag.COLOR_MATRIX_1) })
        onMain { model.develop(negative) }
        val failure = await { model.frame?.scan as? Scan.Failed }
        assertTrue(failure.reason, "ColorMatrix1" in failure.reason)

        val simpler = onMain { model.frame!!.recipe.simpler!! }
        assertEquals(Recipe(Look.Neutral), simpler)
        assertNull(simpler.simpler)
        onMain { model.develop(negative, simpler) }
        awaitScan(simpler)
    }

    @Test fun aJpegKeepsTheLookItWasSavedWith() {
        val negative = openNegative()
        val name = negative.file.nameWithoutExtension
        val daylight = awaitScan(Recipe())
        onMain {
            model.saveJpeg(negative, daylight)
            model.choose(Look.Silver)
        }
        val notice = await { model.status as? Notice }
        assertFalse(notice.text, notice.failed)
        assertTrue(notice.text, notice.text.startsWith("Daylight"))

        val silver = awaitScan(Recipe(Look.Silver))
        onMain { model.saveJpeg(negative, silver) }
        await { (model.status as? Notice)?.takeIf { it.text.startsWith("Silver") } }
        assertArrayEquals(daylight.jpeg, publishedJpeg("${name}_Daylight.jpg"))
        assertArrayEquals(silver.jpeg, publishedJpeg("${name}_Silver.jpg"))
    }

    /** Not all of them are a single word, and Gallery must keep the rest as it is too. */
    @Test fun aJpegIsNamedAfterItsLookToTheLetter() {
        val negative = openNegative()
        // A look that is no longer offered comes last, as giving that up has to be confirmed.
        for (look in Look.entries.filterNot { it.label.all(Char::isLetter) }.sortedByDescending { it.offered }) {
            onMain { model.choose(look) }
            val scan = awaitScan(Recipe(look))
            onMain { model.saveJpeg(negative, scan) }
            val notice = await { (model.status as? Notice)?.takeIf { look.label in it.text } }
            assertFalse(notice.text, notice.failed)
            assertArrayEquals(scan.jpeg, publishedJpeg("${negative.file.nameWithoutExtension}_${look.label}.jpg"))
        }
    }

    @Test fun aJpegOfAnAdjustedFilmSaysSo() {
        val negative = openNegative()
        onMain { model.adjust(tuned) }
        val scan = awaitScan(Recipe(adjustments = tuned))
        onMain { model.saveJpeg(negative, scan) }
        val notice = await { model.status as? Notice }
        assertFalse(notice.text, notice.failed)
        assertTrue(notice.text, notice.text.startsWith("Daylight with adjustments JPEG"))
        assertArrayEquals(scan.jpeg, publishedJpeg("${negative.file.nameWithoutExtension}_Daylight_Adjusted.jpg"))
    }

    @Test fun aGrainyJpegSaysThatItHasGrain() {
        val negative = importSliver()
        val recipe = Recipe(Look.Tungsten, grain = true)
        onMain { model.develop(negative, recipe) }
        val scan = awaitScan(recipe)
        assertArrayEquals(render(negative, recipe), scan.jpeg)

        onMain { model.saveJpeg(negative, scan) }
        val notice = await { model.status as? Notice }
        assertFalse(notice.text, notice.failed)
        assertTrue(notice.text, notice.text.startsWith("Tungsten with grain JPEG"))
        assertArrayEquals(scan.jpeg, publishedJpeg("${negative.file.nameWithoutExtension}_Tungsten_Grain.jpg"))

        // It took a while to make, so it is still there when the photo is opened again.
        await { (queuedFrame().scan?.recipe == recipe.format()).takeIf { it } }
        assertEquals(Recipe(Look.Tungsten).format(), queuedRecipe())
        onMain {
            model.closeFrame()
            model.develop(negative)
        }
        assertArrayEquals(scan.jpeg, awaitScan(recipe).jpeg)
    }

    @Test fun aRenderIsTheSameOnMoreThreadsAndSaysHowFarItIs() {
        val negative = importNegative(ChartDng.encode(orientation = 1))
        val seen = mutableListOf<RenderProgressState>()
        val jpeg = renderJpeg(negative.file, Recipe(), {}, COOL_THREADS) { done, total ->
            seen += RenderProgressState(done, total)
        }
        assertArrayEquals(render(negative, Recipe()), jpeg)
        assertEquals((1..seen.size).map { RenderProgressState(it, seen.size) }, seen)
        assertEquals(100, seen.last().percent)
    }

    @Test fun grainAloneDoesNotSaveTheRecipeAgain() {
        val negative = importSliver()
        val silver = Recipe(Look.Silver)
        onMain { model.develop(negative, silver) }
        awaitScan(silver)
        await { (queuedRecipe() == silver.format()).takeIf { it } }
        requeue(Recipe(Look.Midnight))
        val crystals = silver.copy(grain = true) // Of these, the queue only has the look to remember.
        onMain { model.develop(negative, crystals) }
        awaitScan(crystals)
        SystemClock.sleep(300) // Long enough to write it, if it was going to be.
        assertEquals(Recipe(Look.Midnight).format(), queuedRecipe())
    }

    /** The chart is as small as it looks, and the sliver as long as a whole frame. */
    @Test fun anImportHasSoftCloudsUnlessItIsTooSmall() {
        openNegative()
        assertEquals(Recipe().format() to Recipe().format(), queuedFrame().run { recipe to firstRecipe })
        awaitScan(Recipe())
        assertEquals("As shot", printStatus(Recipe(), await { model.originalRecipe }))
        onMain { model.setGrain(true) } // Then the user still hears why it can't have any.
        val failure = await { model.frame?.scan as? Scan.Failed }
        assertTrue(failure.reason, "1000 pixels" in failure.reason)
        onMain { model.closeFrame() }

        val sliver = importSliver()
        val clouds = Recipe(grain = true, texture = GrainTexture.Clouds)
        val entry = runBlocking { queue.find(sliver.file)!! }
        assertEquals(clouds.format() to clouds.format(), entry.run { recipe to firstRecipe })
        onMain { model.develop(sliver) }
        await { model.frame?.takeIf { it.negative == sliver } }
        val scan = awaitScan(clouds)
        assertArrayEquals(render(sliver, clouds), scan.jpeg)
        assertEquals("As shot", printStatus(clouds, await { model.originalRecipe }))
        onMain { model.closeFrame() }

        onMain { model.chooseNewPhotoLook(Look.Neutral) }
        val plain = importSliver()
        assertEquals(Recipe(Look.Neutral).format(), runBlocking { queue.find(plain.file)!! }.recipe)
    }

    @Test fun explainsWhyAFileWasRefused() {
        val refusals = mapOf(
            "isn't a DNG" to "This is not a negative. ".repeat(100).toByteArray(),
            "no ForwardMatrix1" to ChartDng.encode(orientation = 1) { remove(Tag.FORWARD_MATRIX_1) },
        )
        for ((reason, bytes) in refusals) {
            source.writeBytes(bytes)
            onMain { model.importDng(Uri.fromFile(source)) }

            val notice = await { model.status as? Notice }
            assertTrue(notice.failed)
            assertTrue(notice.text, reason in notice.text)
            assertEquals(emptyList<File>(), originals.listFiles().orEmpty().toList())
        }
    }

    // Results arrive on the main thread, so what follows a call in the same onMain block normally
    // happens before that call's result. It isn't certain: withContext doesn't suspend if its work is
    // already done by the time it would, and then the result is there when the call returns. An import
    // is too slow for that. Copying a small file isn't.

    @Test fun anImportReportsOnTheRollAndNotUnderAnOpenFrame() {
        val negative = importNegative(ChartDng.encode(orientation = 1))
        onMain {
            model.importDng(Uri.fromFile(source))
            assertTrue(model.busy)
            model.develop(negative, Recipe())
            assertNull(model.status)
        }
        await { model.queueFrames.value?.takeIf { it.size == 2 } }
        assertNull(onMain { model.status })

        onMain { model.closeFrame() }
        assertSucceeded()

        // Once seen, it doesn't come back.
        onMain {
            model.develop(negative, Recipe())
            model.closeFrame()
            assertNull(model.status)
        }
    }

    @Test fun anExportReportsOnlyUnderItsOwnFrame() {
        val firstCopy = folder.newFile()
        val secondCopy = folder.newFile()
        // The first export waits until the test releases it, or fails if that takes too long.
        val gate = Gate()
        model = realDarkroom { target ->
            if (target == Uri.fromFile(firstCopy)) gate.pass()
            app.contentResolver.openOutputStream(target, "wt")
        }
        val first = importNegative(ChartDng.encode(orientation = 1))
        val second = importNegative(ChartDng.encode(orientation = 6))
        try {
            onMain {
                model.develop(first, Recipe())
                model.exportOriginal(first, Uri.fromFile(firstCopy))
                model.closeFrame()
                assertNull(model.status)
                model.develop(second, Recipe())
                assertFalse(model.busy)
            }
            // The other frame isn't held up, and hears only about its own export.
            onMain { model.exportOriginal(second, Uri.fromFile(secondCopy)) }
            val notice = await { model.status as? Notice }
            assertFalse(notice.text, notice.failed)
            assertArrayEquals(second.file.readBytes(), secondCopy.readBytes())

            // The first export finishes only now, long after its frame was closed.
            assertEquals(0L, firstCopy.length())
            gate.open()
            await { (firstCopy.length() == first.size).takeIf { it } }
            assertSame(notice, onMain { model.status })
        } finally {
            gate.open()
        }
        onMain { model.develop(first, Recipe()) }
        assertSucceeded()
        assertArrayEquals(first.file.readBytes(), firstCopy.readBytes())
        onMain {
            model.develop(second, Recipe())
            assertNull(model.status)
        }
    }

    @Test fun leavingTheDarkroomDismissesANoticeButNotARunningImport() {
        importNegative(ChartDng.encode(orientation = 1))
        onMain {
            assertTrue(model.status is Notice)
            model.closeFrame()
            assertNull(model.status)

            model.importDng(Uri.fromFile(source))
            model.closeFrame()
            assertTrue(model.busy)
        }
        assertSucceeded()
    }

    @Test fun aRenderThatFailsAfterItsFrameClosedDoesNotReopenIt() {
        val broken = register("broken.dng", "This is not a negative.".toByteArray())
        onMain {
            model.develop(broken, Recipe())
            SystemClock.sleep(300) // Long enough to fail, with the result waiting for this thread.
            model.closeFrame()
        }
        instrumentation.waitForIdleSync()
        assertNull(onMain { model.frame })
    }

    override fun firstDarkroom() = realDarkroom()

    /** Opens a darkroom that renders through the real engine, as after process death unless [saved] is another one. */
    private fun realDarkroom(
        saved: SavedStateHandle = this.saved,
        atOnce: DarkroomModel.() -> Unit = {},
        openExport: (Uri) -> OutputStream? = app.contentResolver::openToReplace,
    ): DarkroomModel = darkroom(
        saved, renderWhole = ::renderJpeg, renderOpen = ::renderScan, atOnce = atOnce, openExport = openExport,
    )

    /** Opens the darkroom as after a swipe from recents, when Android has nothing saved either. */
    private fun restart() {
        model = realDarkroom(SavedStateHandle())
    }

    private fun openNegative(): Negatives.Negative {
        val negative = importNegative(ChartDng.encode(orientation = 1))
        onMain { model.develop(negative) }
        await { model.frame?.takeIf { it.negative == negative } }
        return negative
    }

    /** From now on, no frame of the queue can change. New ones can still join. */
    private fun breakRecipes() = database.openHelper.writableDatabase.execSQL(
        "CREATE TRIGGER broken BEFORE UPDATE ON frames BEGIN SELECT RAISE(ABORT, 'Broken'); END",
    )

    private fun repairRecipes() = database.openHelper.writableDatabase.execSQL("DROP TRIGGER broken")

    /** The only frame, as the queue has stored it. */
    private fun queuedFrame(): QueueFrame = runBlocking { queue.frames.first().single() }

    /** What the only frame is to be developed with. */
    private fun queuedRecipe(): String = queuedFrame().recipe

    private fun requeue(recipe: Recipe) = runBlocking {
        queue.develop(queue.frames.first().single().original, recipe.format())
    }

    private fun awaitScan(recipe: Recipe): Scan.Ready {
        val scan = await { model.frame?.scan as? Scan.Ready }
        assertEquals(recipe, scan.recipe)
        assertEquals(recipe, onMain { model.frame?.recipe })
        return scan
    }

    /** The JPEG the darkroom should make of [negative]. The engine always draws the same pixels. */
    private fun render(negative: Negatives.Negative, recipe: Recipe): ByteArray {
        val scan = with(recipe) { NeutralRenderer.render(negative.file, look, grain, adjustments, texture = texture) }
        return NeutralRenderer.encodeJpeg(scan, JPEG_QUALITY, threads = 1)
    }

    /** A sliver of film, as long as a whole frame but only four pixels high, so that its grain is quick. */
    private fun importSliver(): Negatives.Negative {
        val across = 51
        return importNegative(
            ChartDng.encode(orientation = 1, across = across) {
                put(Tag.DEFAULT_CROP_SIZE, longs(ChartDng.CROP_WIDTH * across, 4))
            },
        )
    }

    private fun importNegative(dng: ByteArray): Negatives.Negative {
        val before = model.negatives.list()
        source.writeBytes(dng)
        onMain { model.importDng(Uri.fromFile(source)) }
        assertSucceeded()
        return (model.negatives.list() - before).single()
    }

    /** Puts a file on the roll as it is. An import would check it first. */
    private fun register(name: String, bytes: ByteArray): Negatives.Negative {
        val file = File(originals, name).apply { writeBytes(bytes) }
        runBlocking { queue.ensureRegistered(file) }
        return model.negatives.find(name)!!
    }

    private fun assertSucceeded() {
        val notice = await { model.status as? Notice }
        assertFalse(notice.text, notice.failed)
    }

    private fun publishedJpeg(name: String): ByteArray {
        val columns = arrayOf(Media._ID, Media.RELATIVE_PATH, Media.IS_PENDING)
        return app.contentResolver.query(photos, columns, "${Media.DISPLAY_NAME} = ?", arrayOf(name), null)!!.use {
            assertEquals(1, it.count)
            it.moveToFirst()
            assertEquals("Pictures/Clicada/", it.getString(1))
            assertEquals(0, it.getInt(2))
            val photo = Uri.withAppendedPath(photos, it.getString(0))
            app.contentResolver.openInputStream(photo)!!.use { stream -> stream.readBytes() }
        }
    }

    private val photos get() = Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
}
