package com.camapp.probe

import android.net.Uri
import android.os.PowerManager.THERMAL_STATUS_CRITICAL
import android.os.PowerManager.THERMAL_STATUS_MODERATE
import android.os.PowerManager.THERMAL_STATUS_NONE
import android.os.PowerManager.THERMAL_STATUS_SEVERE
import android.os.SystemClock
import androidx.lifecycle.SavedStateHandle
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.queue.Stage
import com.camapp.probe.render.CameraKit
import com.camapp.probe.render.ChartDng
import com.camapp.probe.render.FilmBody
import com.camapp.probe.render.GrainTexture
import com.camapp.probe.render.Look
import com.camapp.probe.resources.COOLING_MS
import com.camapp.probe.resources.Heat
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** How the darkroom, its editor and the camera share one real queue. Only the renders are made up. */
internal class DarkroomQueueTest : QueuedDarkroom() {
    @Test fun aCaptureDevelopsWithoutBeingOpened() {
        show()
        capture("CAM_1_1.dng")
        val first = awaitStage(1, Stage.Ready)
        assertEquals(Recipe().format(), first.scan?.recipe)
        assertTrue(first.scan!!.thumbnail.isFile)

        capture("CAM_2_1.dng")
        awaitStage(2, Stage.Ready)
        assertEquals(listOf(2L, 1L), onMain { model.queueFrames.value!!.map { it.number } })
        assertNull(onMain { model.frame ?: model.status })
    }

    @Test fun aCaptureJoinsTheRollWhileAnotherDevelops() {
        show()
        stuck = File(originals, "CAM_1_1.dng")
        capture("CAM_1_1.dng")
        awaitStage(1, Stage.Developing)
        capture("CAM_2_1.dng")
        awaitStage(2, Stage.Waiting)
        assertEquals(Stage.Developing, onMain { frame(1)?.stage })
        stuck = null
        awaitStage(2, Stage.Ready)
    }

    @Test fun anImportJoinsTheQueue() {
        val source = File(folder.root, "picked").apply { writeBytes(ChartDng.encode(orientation = 1)) }
        onMain { model.importDng(Uri.fromFile(source)) }
        val notice = await { model.status as? Notice }
        assertFalse(notice.text, notice.failed)
        assertTrue(awaitStage(1, Stage.Waiting).negative.imported)
        assertEquals(0, renders.get()) // The app isn't on screen.
        show()
        awaitStage(1, Stage.Ready)
    }

    @Test fun newPhotosStartWithTheChosenLook() {
        assertEquals(Look.Daylight, onMain { model.newPhotoLook })
        onMain { model.chooseNewPhotoLook(Look.Silver) }
        capture("CAM_1_1.dng")
        assertEquals(Recipe(Look.Silver).format(), awaitStage(1, Stage.Waiting).recipe)

        onMain { model.chooseNewPhotoLook(Look.Neutral) }
        val source = File(folder.root, "picked").apply { writeBytes(ChartDng.encode(orientation = 1)) }
        onMain {
            model.importDng(Uri.fromFile(source))
            model.chooseNewPhotoLook(Look.Midnight) // Too late for the one that is being copied.
        }
        assertEquals(Recipe(Look.Neutral).format(), awaitStage(2, Stage.Waiting).recipe)
        assertEquals(Recipe(Look.Silver).format(), onMain { frame(1)?.recipe })
    }

    @Test fun aCaptureStartsWithTheLookItWasTakenWith() {
        onMain { model.chooseNewPhotoLook(Look.Silver) }
        capture("CAM_1_1.dng", Look.Ochre) // It took a while to write.
        assertEquals(Recipe(Look.Ochre).format(), awaitStage(1, Stage.Waiting).recipe)
    }

    @Test fun photosFromBeforeKeepTheirRecipesToTheLetter() {
        val original = capture("CAM_1_1.dng")
        awaitStage(1, Stage.Waiting)
        val written = "look=Tungsten\ngrain=false\nstops=0.5\nkelvin=3200\nglow=1.0\nlift=0.0"
        runBlocking { queue.develop(original, written) }
        onMain { model.chooseNewPhotoLook(Look.Silver) }
        closeDarkrooms()

        startQueue()
        model = darkroom()
        assertEquals(Look.Silver, onMain { model.newPhotoLook })
        assertEquals(written, awaitStage(1, Stage.Waiting).recipe)
    }

    /** All darkrooms share that queue, and it insists on the default recipe that it was made with. */
    @Test fun theQueueOfTheAppAcceptsADarkroomWithAnotherLook() {
        closeDarkrooms()
        startQueueOfTheApp()
        model = darkroom()
        await { model.queueFrames.value }
        capture("CAM_1_1.dng")
        awaitStage(1, Stage.Waiting)
        onMain { model.chooseNewPhotoLook(Look.Silver) }
        closeDarkrooms()

        val before = queue
        startQueueOfTheApp()
        assertSame(before, queue)
        model = darkroom()
        assertEquals(Look.Silver, onMain { model.newPhotoLook })
        capture("CAM_2_1.dng")
        assertEquals(Recipe(Look.Silver).format(), awaitStage(2, Stage.Waiting).recipe)
        assertEquals(Recipe(Look.Daylight).format(), onMain { frame(1)?.recipe })
    }

    @Test fun newPhotosCannotStartWithALookThatIsNoLongerOffered() {
        onMain {
            assertThrows(IllegalArgumentException::class.java) { model.chooseNewPhotoLook(Look.BlackSun) }
            assertEquals(Look.Daylight, model.newPhotoLook)
        }
    }

    @Test fun aPauseHoldsTheQueueUntilItIsResumed() {
        onMain { model.pauseQueue() }
        await { model.queuePaused.value.takeIf { it } }
        show()
        capture("CAM_1_1.dng")
        awaitStage(1, Stage.Waiting)
        SystemClock.sleep(300) // Long enough to start, if it was going to.
        assertEquals(0, renders.get())

        // It outlives the darkroom.
        closeDarkrooms()
        model = darkroom()
        show()
        await { model.queuePaused.value.takeIf { it } }
        onMain { model.resumeQueue() }
        awaitStage(1, Stage.Ready)
        assertFalse(onMain { model.queuePaused.value })
    }

    @Test fun theQueueStandsStillWhileAPhotoIsOpen() {
        show()
        stuck = File(originals, "CAM_1_1.dng")
        capture("CAM_1_1.dng")
        awaitStage(1, Stage.Developing)
        val second = capture("CAM_2_1.dng")
        awaitStage(2, Stage.Waiting)

        onMain { model.develop(model.negatives.find(second.name)!!) }
        // Renders take turns, so this one only comes if the other has stopped.
        await { model.frame?.scan as? Scan.Ready }
        stuck = null
        awaitStage(1, Stage.Waiting)
        SystemClock.sleep(300)
        assertEquals(2, renders.get())

        onMain { model.closeFrame() }
        awaitStage(1, Stage.Ready)
        awaitStage(2, Stage.Ready)
    }

    @Test fun theQueueCarriesOnIfThePhotoToOpenIsGone() {
        val saved = SavedStateHandle(mapOf("open" to "CAM_9_9.dng"))
        model = darkroom(saved = saved)
        show()
        capture("CAM_1_1.dng")
        awaitStage(1, Stage.Ready)
        assertNull(onMain { model.frame })
    }

    @Test fun aPhotoOpensWithTheScanThatTheQueueMade() {
        val entry = developed()
        onMain { model.open(entry) }
        val scan = await { model.frame?.scan as? Scan.Ready }
        assertEquals(1, renders.get())
        assertEquals(Recipe(), scan.recipe)
        val cached = entry.scan!!
        assertEquals(cached.width to cached.height, scan.width to scan.height)
        assertArrayEquals(cached.jpeg.readBytes(), scan.jpeg)
    }

    @Test fun theQueueTakesOverTheRecipeOfTheEditor() {
        val entry = developed()
        val silver = Recipe(Look.Silver)
        onMain { model.open(entry) }
        await { model.frame?.scan as? Scan.Ready }
        onMain { model.choose(Look.Silver) }
        await { (model.frame?.scan as? Scan.Ready)?.takeIf { it.recipe == silver } }
        await { frame(1)?.takeIf { it.recipe == silver.format() } }
        onMain { model.closeFrame() }
        val scan = await { frame(1)?.takeIf { it.stage == Stage.Ready }?.scan }
        assertEquals(silver.format(), scan.recipe)
    }

    /** What a new photo starts with, from the shutter to a restart. The editor has nothing to render. */
    @Test fun theQueueDevelopsSoftCloudsAndThePhotoIsAsShot() {
        val made = CopyOnWriteArrayList<Recipe>()
        closeDarkrooms()
        model = darkroom(develop = { file, recipe, checkActive ->
            made += recipe
            render(file, recipe, checkActive)
        })
        val taken = Recipe.starting(Look.Silver, CameraKit(FilmBody.HalfFrame))
        val entry = developed(recipe = taken)
        assertEquals(List(3) { taken.format() }, entry.run { listOf(recipe, firstRecipe, scan?.recipe) })
        assertFalse(entry.edited)

        for (restart in listOf(false, true)) {
            if (restart) restartTheApp()
            onMain { model.open(entry) }
            assertArrayEquals(entry.scan!!.jpeg.readBytes(), awaitScan(taken).jpeg)
            assertEquals(taken, await { model.originalRecipe })
            assertEquals("As shot", onMain { printStatus(model.frame!!.recipe, model.originalRecipe) })
            onMain { model.closeFrame() }
        }
        SystemClock.sleep(300) // Long enough for the queue to start, if it was going to.
        assertEquals(listOf(taken), made)
        assertEquals(entry, onMain { frame(1) })
    }

    @Test fun aPhotoTakenWithGrainStaysSmoothOnceThatIsTurnedOffUntilItIsReset() {
        val entry = developed(recipe = grainy)
        onMain { model.open(entry) }
        val taken = awaitScan(grainy)
        onMain { model.setGrain(false) }
        val smooth = awaitScan(Recipe())
        awaitKept(Recipe())
        for (restart in listOf(false, true)) {
            if (restart) restartTheApp() else onMain { model.closeFrame() }
            SystemClock.sleep(300) // Long enough for the queue to give it grain, if it was going to.
            onMain { model.open(entry) }
            assertArrayEquals(smooth.jpeg, awaitScan(Recipe()).jpeg)
            assertEquals(Recipe().format(), onMain { frame(1)?.recipe })
            assertEquals(grainy, await { model.originalRecipe })
            assertEquals("Edited", onMain { printStatus(model.frame!!.recipe, model.originalRecipe) })
        }
        assertEquals(2, renders.get())

        // Holding for the original shows the grain, but only a reset keeps it.
        onMain { model.compareOriginal() }
        assertArrayEquals(taken.jpeg, awaitScan(grainy).jpeg)
        onMain { model.compareOriginal() }
        awaitScan(Recipe())
        assertEquals(Recipe().format(), onMain { frame(1)?.recipe })
        onMain { model.resetPrint() }
        awaitScan(grainy)
        val kept = awaitKept(grainy)
        assertEquals(grainy.format() to false, kept.recipe to kept.edited)
    }

    /** Until the last step, no render ever ends here, neither of the queue nor of the editor. */
    @Test fun turningGrainOffCountsForAPhotoThatNeverCameOut() {
        stuck = File(originals, "CAM_1_1.dng")
        show()
        capture("CAM_1_1.dng", grainy)
        val entry = awaitStage(1, Stage.Developing)
        onMain { model.open(entry) }
        await { model.frame }
        onMain {
            assertEquals(grainy, model.frame?.recipe)
            model.setGrain(false)
            model.closeFrame()
        }
        await { frame(1)?.takeIf { it.recipe == Recipe().format() } }
        onMain { model.open(entry) }
        assertEquals(Recipe(), await { model.frame?.recipe })
        onMain { model.closeFrame() }
        stuck = null
        assertEquals(Recipe().format(), awaitStage(1, Stage.Ready).scan?.recipe)
    }

    /** As with a photo that is too small for it. */
    @Test fun aPhotoWhoseGrainFailedInTheQueueCanGoWithout() {
        failure = IllegalArgumentException("Too small.")
        show()
        capture("CAM_1_1.dng", grainy)
        val entry = awaitStage(1, Stage.Failed)
        onMain { model.open(entry) }
        await { model.frame?.scan as? Scan.Failed }
        failure = null
        onMain {
            model.develop(entry.negative, model.frame!!.recipe.simpler!!)
            model.closeFrame() // Before it is there, so the rest is up to the queue.
        }
        val ready = await { frame(1)?.takeIf { it.stage == Stage.Ready } }
        assertEquals(Recipe().format() to Recipe().format(), ready.recipe to ready.scan?.recipe)
    }

    /** Earlier versions kept soft clouds like crystals, with a smooth recipe for the queue. */
    @Test fun softCloudsFromAnEarlierVersionStay() {
        val entry = developed()
        val jpeg = entry.scan!!.jpeg.readBytes()
        runBlocking { queue.keepScan(entry.original, Recipe().format(), jpeg, madeWith = grainy.format()) }
        assertEquals(Recipe().format(), awaitKept(grainy).recipe)
        onMain { model.open(entry) }
        assertArrayEquals(jpeg, awaitScan(grainy).jpeg)
        await { frame(1)?.takeIf { it.recipe == grainy.format() && it.stage == Stage.Ready } }
        assertEquals(1, renders.get())
    }

    @Test fun aFinishedGrainRenderIsStillThereWhenThePhotoIsOpenedAgain() {
        val entry = developed()
        val scan = developGrain(entry)
        val kept = awaitKept(grainy)
        assertEquals(grainy.format() to Stage.Ready, kept.run { recipe to stage })
        assertArrayEquals(scan.jpeg, kept.scan!!.jpeg.readBytes())
        await { (!entry.scan!!.jpeg.exists()).takeIf { it } }

        val ways = listOf<() -> Unit>(
            { onMain { model.closeFrame() } },
            {
                closeDarkrooms()
                startQueue()
                model = darkroom()
                show()
                awaitStage(1, Stage.Ready)
            },
        )
        for (leave in ways) {
            leave()
            SystemClock.sleep(300) // Long enough for the queue to start, if it was going to.
            onMain { model.open(entry) }
            assertArrayEquals(scan.jpeg, awaitScan(grainy).jpeg)
            assertEquals(grainy, onMain { model.frame?.recipe })
        }
        assertEquals(2, renders.get())
    }

    /** The queue keeps scans by their recipe, so it mustn't take one texture for the other. */
    @Test fun crystalsAreKeptAndComeBackUntilGrainIsTurnedOff() {
        val entry = developed()
        developGrain(entry)
        awaitKept(grainy)
        onMain { model.setGrainTexture(GrainTexture.Crystals) }
        val scan = awaitScan(crystals)
        val kept = awaitKept(crystals)
        // If the scan gets lost, the queue only has a smooth one to make.
        assertEquals(Recipe().format() to Stage.Ready, kept.run { recipe to stage })
        assertArrayEquals(scan.jpeg, kept.scan!!.jpeg.readBytes())
        assertEquals("Clouds were taken for crystals", 3, renders.get())

        for (restart in listOf(false, true)) {
            if (restart) {
                closeDarkrooms()
                startQueue()
                model = darkroom()
                show()
                awaitStage(1, Stage.Ready)
            } else {
                onMain { model.closeFrame() }
            }
            SystemClock.sleep(300) // Long enough for the queue to start, if it was going to.
            onMain { model.open(entry) }
            assertArrayEquals(scan.jpeg, awaitScan(crystals).jpeg)
        }
        assertEquals(3, renders.get())

        onMain { model.setGrain(false) }
        awaitScan(Recipe())
        awaitKept(Recipe())
        await { (!kept.scan!!.jpeg.exists()).takeIf { it } }
        onMain {
            model.closeFrame()
            model.open(entry)
        }
        awaitScan(Recipe())
        assertEquals(4, renders.get())
    }

    /** No smooth render ever ends here until the app has restarted. */
    @Test fun turningCrystalsOffCountsBeforeThePhotoIsSmooth() {
        val entry = developed()
        developGrain(entry)
        onMain { model.setGrainTexture(GrainTexture.Crystals) }
        awaitScan(crystals)
        awaitKept(crystals)
        stuck = entry.original
        onMain {
            model.setGrain(false)
            model.closeFrame()
            model.open(entry)
        }
        assertEquals(Recipe(), await { model.frame?.recipe })
        closeDarkrooms()
        startQueue()
        model = darkroom()
        onMain { model.open(entry) }
        assertEquals(Recipe(), await { model.frame?.recipe })
        stuck = null
        awaitScan(Recipe())
    }

    @Test fun aPhotoWhoseGrainWasTurnedOffOpensSmooth() {
        val entry = developed()
        developGrain(entry)
        awaitKept(grainy)
        onMain {
            model.closeFrame()
            model.open(entry)
        }
        awaitScan(grainy)
        onMain { model.setGrain(false) }
        awaitScan(Recipe())
        awaitKept(Recipe())
        onMain {
            model.closeFrame()
            model.open(entry)
        }
        awaitScan(Recipe())
        assertEquals(3, renders.get())
    }

    /** No smooth render ever ends here. */
    @Test fun turningGrainOffCountsBeforeThePhotoIsSmooth() {
        val entry = developed()
        developGrain(entry)
        val kept = awaitKept(grainy)
        stuck = entry.original
        onMain {
            model.setGrain(false)
            model.closeFrame()
            model.open(entry)
        }
        assertEquals(Recipe(), await { model.frame?.recipe })
        assertTrue(onMain { model.frame?.scan is Scan.Developing })
        // Until there is another one, the roll still has something to show.
        assertTrue(kept.scan!!.thumbnail.isFile)

        closeDarkrooms()
        startQueue()
        model = darkroom()
        onMain { model.open(entry) }
        assertEquals(Recipe(), await { model.frame?.recipe })

        stuck = null
        awaitScan(Recipe())
        assertEquals(Stage.Ready, awaitKept(Recipe()).stage)
        await { (!kept.scan!!.jpeg.exists()).takeIf { it } }
    }

    @Test fun saysWhenGrainCannotBeTurnedOffForGood() {
        val entry = developed()
        developGrain(entry)
        awaitKept(grainy)
        onMain { // So that the editor no longer has the smooth scan from before.
            model.closeFrame()
            model.open(entry)
        }
        awaitScan(grainy)
        val sql = database.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER broken BEFORE UPDATE ON frames BEGIN SELECT RAISE(ABORT, 'Broken'); END")
        stuck = entry.original
        onMain { model.setGrain(false) }
        assertTrue(await { model.unremembered }.failed)

        // The smooth scan tries once more.
        sql.execSQL("DROP TRIGGER broken")
        stuck = null
        awaitScan(Recipe())
        awaitKept(Recipe())
        await { (model.unremembered == null).takeIf { it } }
    }

    /** The queue is busy when the grain is finished, so all that follows has to wait in line. */
    @Test fun grainThatIsTurnedOffWhileItIsBeingKeptDoesNotComeBack() {
        val entry = developed()
        closeDarkrooms()
        val silver = Recipe(Look.Silver, grain = true)
        lateinit var release: () -> Unit
        model = darkroom(develop = { file, recipe, checkActive ->
            if (recipe == silver) release = occupyQueue()
            render(file, recipe, checkActive)
        })
        onMain { model.develop(entry.negative, silver) }
        awaitScan(silver)
        onMain {
            model.setGrain(false)
            model.closeFrame()
        }
        release()
        closeDarkrooms() // Waits for everything that was on its way.

        model = darkroom()
        onMain { model.open(entry) }
        assertEquals(Recipe(Look.Silver), await { model.frame?.recipe })
    }

    /** No render ever ends here after the first grain. */
    @Test fun turningGrainOffAlsoCountsForTheLookThatThePhotoLastCameOutWith() {
        val entry = developed()
        developGrain(entry)
        awaitKept(grainy)
        stuck = entry.original
        onMain {
            model.choose(Look.Silver)
            assertEquals(Recipe(Look.Silver).grainy, model.frame?.recipe)
            model.setGrain(false)
            model.closeFrame()
            model.open(entry)
        }
        assertEquals(Recipe(), await { model.frame?.recipe })
        stuck = null
        awaitScan(Recipe())
    }

    @Test fun saysWhenGrainCannotBeKeptAndTriesAgainOnceTheUserIsBack() {
        val entry = developed()
        breakGrain()
        val scan = developGrain(entry, crystals)
        val notice = await { model.unremembered }
        assertTrue(notice.text, notice.failed && "Save the JPEG" in notice.text)
        assertSame(scan, onMain { model.frame?.scan })
        assertEquals(entry, onMain { frame(1) }) // The last good scan stays.
        assertTrue(entry.scan!!.jpeg.exists())

        database.openHelper.writableDatabase.execSQL("DROP TRIGGER broken")
        onMain {
            model.setVisible(false)
            model.setVisible(true)
        }
        assertArrayEquals(scan.jpeg, awaitKept(crystals).scan!!.jpeg.readBytes())
        await { (model.unremembered == null).takeIf { it } }
    }

    /** They aren't lost then, so there is nothing to say. */
    @Test fun softCloudsThatCannotBeKeptAreUpToTheQueue() {
        val entry = developed()
        breakGrain()
        developGrain(entry)
        val waiting = await { frame(1)?.takeIf { it.recipe == grainy.format() } }
        assertEquals(Stage.Waiting to entry.scan, waiting.run { stage to scan })
        database.openHelper.writableDatabase.execSQL("DROP TRIGGER broken")
        onMain {
            assertNull(model.unremembered)
            model.closeFrame()
        }
        assertEquals(grainy.format(), awaitStage(1, Stage.Ready).scan?.recipe)
        assertNull(onMain { model.trouble })
        assertEquals(3, renders.get())
    }

    @Test fun saysOnTheRollWhenGrainIsLostAfterThePhotoWasClosed() {
        val entry = developed()
        closeDarkrooms()
        breakGrain()
        lateinit var release: () -> Unit
        model = darkroom(develop = { file, recipe, checkActive ->
            if (recipe == crystals) release = occupyQueue()
            render(file, recipe, checkActive)
        })
        onMain { model.develop(entry.negative, crystals) }
        awaitScan(crystals)
        onMain {
            model.closeFrame()
            assertNull(model.trouble)
        }
        release()
        assertTrue(await { model.trouble }.failed)
        assertEquals(entry.scan, await { frame(1) }.scan)
        onMain {
            model.closeFrame() // As when leaving the roll.
            assertNull(model.trouble)
        }
    }

    /** The worker is free to go on once the photo is closed, but there must be nothing for it to do. */
    @Test fun closingAPhotoWhileItsGrainIsBeingKeptStartsNoRender() {
        val entry = developed()
        val silver = Recipe(Look.Silver, grain = true)
        onMain { model.open(entry) }
        awaitScan(Recipe())
        val gate = holdNextScan()
        onMain { model.develop(entry.negative, silver) }
        val scan = awaitScan(silver)
        gate.awaitArrival()
        onMain { model.closeFrame() }
        SystemClock.sleep(300) // Long enough to start, if it was going to.
        assertEquals(entry, onMain { frame(1) })

        gate.open()
        val kept = awaitKept(silver)
        assertEquals(Recipe(Look.Silver).format() to Stage.Ready, kept.run { recipe to stage })
        assertArrayEquals(scan.jpeg, kept.scan!!.jpeg.readBytes())
        SystemClock.sleep(300)
        assertEquals(2, renders.get())
    }

    /** The second attempt begins while the first can still fail, so it mustn't count on that one. */
    @Test fun aLookIsKeptAlthoughAnEarlierAttemptAtItFails() {
        val entry = developed()
        val silver = Recipe(Look.Silver)
        onMain { model.open(entry) }
        awaitScan(Recipe())
        val sql = database.openHelper.writableDatabase
        val gate = Gate()
        onWritten = {
            onWritten = { sql.execSQL("DROP TRIGGER broken") } // Just in time for the second.
            sql.execSQL("CREATE TRIGGER broken BEFORE UPDATE ON frames BEGIN SELECT RAISE(ABORT, 'Broken'); END")
            gate.pass()
        }
        onMain { model.choose(Look.Silver) }
        val scan = awaitScan(silver)
        gate.awaitArrival()
        onMain {
            model.compare()
            model.compare() // Which finishes the same film again.
            assertSame(scan, model.frame?.scan)
        }
        gate.open()

        val kept = awaitKept(silver)
        assertEquals(silver.format() to Stage.Ready, kept.run { recipe to stage })
        assertArrayEquals(scan.jpeg, kept.scan!!.jpeg.readBytes())
        closeDarkrooms() // Waits for everything that was on its way.
        assertNull(model.unremembered ?: model.trouble)
    }

    @Test fun aPhotoThatIsOpenAgainHearsNothingOfALossFromBefore() {
        val entry = developed()
        breakGrain()
        val ways = listOf<() -> Unit>(
            { model.open(entry) }, // Waits until the queue has given up on the grain.
            { model.develop(entry.negative, Recipe()) }, // Is there before that.
        )
        for (reopen in ways) {
            val gate = holdNextScan()
            developGrain(entry, crystals)
            gate.awaitArrival()
            onMain {
                model.closeFrame()
                reopen()
            }
            gate.open()
            val scan = awaitScan(Recipe())
            closeDarkrooms() // Waits for everything that was on its way.
            assertSame(scan, model.frame?.scan)
            assertNull(model.unremembered ?: model.trouble)
            assertEquals(entry.scan, runBlocking { queue.find(entry.original) }?.scan)
            model = darkroom()
        }
    }

    /** By the time that a retry gets its turn, there can be nothing left to retry. */
    @Test fun aLateRetryKeepsTheGrain() {
        val entry = developed()
        developGrain(entry)
        awaitKept(grainy)
        onMain {
            model.closeFrame()
            model.retryFrame(entry)
            model.open(entry) // Waits for the retry.
        }
        awaitScan(grainy)
    }

    @Test fun aPhotoWhoseGrainIsUnfinishedOpensSmooth() {
        val entry = developed()
        onMain { model.open(entry) }
        awaitScan(Recipe())
        stuck = entry.original
        onMain { model.setGrain(true) }
        await { renders.get().takeIf { it == 2 } }
        onMain {
            model.closeFrame()
            model.open(entry)
        }
        awaitScan(Recipe())
        assertEquals(2, renders.get())
    }

    /** Nobody asked for crystals again, so nobody should have to wait for them. Soft clouds are made again. */
    @Test fun aPhotoWhoseScanIsDamagedOpensWithWhatTheQueueHasForIt() {
        val entry = developed()
        for ((recipe, next) in listOf(crystals to Recipe(), grainy to grainy)) {
            onMain { model.develop(entry.negative, recipe) }
            awaitScan(recipe)
            val damaged = awaitKept(recipe).scan!!
            onMain { model.closeFrame() }
            damaged.jpeg.writeText("Not a JPEG")
            val before = renders.get()
            onMain { model.open(entry) }
            awaitScan(next)
            val kept = await { frame(1)?.takeIf { it.scan != null && it.scan != damaged } }
            assertEquals(next.format() to Stage.Ready, kept.run { this.recipe to stage })
            assertEquals(next.format(), kept.scan?.recipe)
            assertFalse(damaged.jpeg.exists())
            assertEquals(before + 1, renders.get())
        }
    }

    /** Only the film is what the user chose for the photo. */
    @Test fun aComparisonLeavesTheKeptScanAlone() {
        val entry = developed()
        developGrain(entry)
        val kept = awaitKept(grainy)
        onMain { model.compare() }
        awaitScan(Recipe(Look.Neutral))
        onMain { model.compare() }
        awaitScan(grainy)
        SystemClock.sleep(300) // Long enough to replace it, if it was going to be.
        assertEquals(kept, onMain { frame(1) })
    }

    @Test fun aFailedFrameSaysWhyAndCanBeRetried() {
        failure = IllegalArgumentException("Too small.")
        show()
        capture("CAM_1_1.dng")
        val failed = awaitStage(1, Stage.Failed)
        assertEquals("Too small.", failed.failure)
        failure = null
        onMain { model.retryFrame(failed) }
        awaitStage(1, Stage.Ready)
    }

    @Test fun aLackOfMemoryStopsTheQueueUntilTheUserRetries() {
        failure = OutOfMemoryError()
        show()
        capture("CAM_1_1.dng")
        await { model.queueProblem.value?.takeIf { it == QueueProblem.Memory } }
        failure = null
        onMain { model.retryQueue() }
        awaitStage(1, Stage.Ready)
        assertNull(onMain { model.queueProblem.value })
    }

    @Test fun theQueueLeavesCoresForTheCameraAndForAWarmPhone() {
        show()
        fun develop(number: Long) {
            capture("CAM_${number}_1.dng")
            awaitStage(number, Stage.Ready)
        }
        develop(1)
        onMain { model.setCameraOpen(true) }
        develop(2)
        onMain { model.setCameraOpen(false) }
        develop(3)
        onMain { phone.thermalStatus = THERMAL_STATUS_MODERATE } // The gate looks before each frame.
        develop(4)
        assertEquals(listOf(5, 3, 5, 3), paces.map { it.threads })
    }

    @Test fun aClosedDarkroomNoLongerWatchesThePhone() {
        show()
        assertEquals(1 to 1, onMain { phone.watchers })
        closeDarkrooms()
        assertEquals(0 to 0, onMain { phone.watchers })
    }

    @Test fun showsWhatThePhoneAllows() {
        assertFalse(onMain { model.resources.value.canDevelop })
        onMain { phone.thermalStatus = THERMAL_STATUS_CRITICAL }
        show()
        assertEquals(Heat.CameraHeld, onMain { model.resources.value.heat })
        assertFalse(onMain { model.resources.value.canUseCamera })
        capture("CAM_1_1.dng")
        awaitStage(1, Stage.Waiting)

        onMain {
            phone.thermalStatus = THERMAL_STATUS_NONE
            phone.lowMemory = true
            model.onMemoryPressure()
            assertTrue(model.resources.value.lowMemory)
            phone.uptime += COOLING_MS
            model.onMemoryPressure()
            assertTrue(model.resources.value.canUseCamera)
            assertFalse(model.resources.value.canDevelop)
        }
        assertEquals(0, renders.get())
        onMain {
            phone.lowMemory = false
            model.onMemoryPressure()
        }
        awaitStage(1, Stage.Ready)
    }

    @Test fun heatAndLeavingTheAppStopARender() {
        show()
        stuck = File(originals, "CAM_1_1.dng")
        capture("CAM_1_1.dng")
        awaitStage(1, Stage.Developing)
        onMain { model.setVisible(false) }
        awaitStage(1, Stage.Waiting)
        show()
        awaitStage(1, Stage.Developing)
        onMain {
            phone.thermalStatus = THERMAL_STATUS_SEVERE
            model.onMemoryPressure()
        }
        awaitStage(1, Stage.Waiting)
    }

    private val grainy = Recipe().grainy
    private val crystals = grainy.copy(texture = GrainTexture.Crystals)

    /** From now on, the queue can't take a scan with grain, but anything else. */
    private fun breakGrain() = database.openHelper.writableDatabase.execSQL(
        "CREATE TRIGGER broken BEFORE UPDATE ON frames WHEN NEW.scan_recipe LIKE '%grain=true%' " +
            "BEGIN SELECT RAISE(ABORT, 'Broken'); END",
    )

    private fun restartTheApp() {
        closeDarkrooms()
        startQueue()
        model = darkroom()
        show()
        awaitStage(1, Stage.Ready)
    }

    /** Opens a photo that the queue has developed without grain, and has the editor give it some. */
    private fun developGrain(entry: QueueFrame, recipe: Recipe = grainy): Scan.Ready {
        onMain { model.open(entry) }
        awaitScan(Recipe())
        onMain { model.develop(entry.negative, recipe) }
        return awaitScan(recipe)
    }

    private fun awaitScan(recipe: Recipe): Scan.Ready =
        await { (model.frame?.scan as? Scan.Ready)?.takeIf { it.recipe == recipe } }

    /** Waits until the queue has a scan with [recipe]. */
    private fun awaitKept(recipe: Recipe): QueueFrame =
        await { frame(1)?.takeIf { it.scan?.recipe == recipe.format() } }
}
