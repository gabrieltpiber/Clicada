package com.camapp.probe

import android.net.Uri
import android.os.PowerManager.THERMAL_STATUS_CRITICAL
import android.os.PowerManager.THERMAL_STATUS_NONE
import android.os.PowerManager.THERMAL_STATUS_SEVERE
import android.os.SystemClock
import androidx.lifecycle.SavedStateHandle
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.queue.Stage
import com.camapp.probe.render.ChartDng
import com.camapp.probe.render.Look
import com.camapp.probe.resources.COOLING_MS
import com.camapp.probe.resources.Heat
import java.io.File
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
        capture("CAM_1_1.dng")
        awaitStage(1, Stage.Waiting)
        val written = "look=Tungsten\ngrain=false\nstops=0.5\nkelvin=3200\nglow=1.0\nlift=0.0"
        runBlocking { queue.develop(1, written) }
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

    @Test fun aFinishedGrainRenderIsStillThereWhenThePhotoIsOpenedAgain() {
        val entry = developed()
        val scan = developGrain(entry)
        // If the scan gets lost, the queue only has a smooth one to make.
        val kept = awaitKept(grainy)
        assertEquals(Recipe().format() to Stage.Ready, kept.run { recipe to stage })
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
        assertEquals(Scan.Developing, onMain { model.frame?.scan })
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

    /** Nobody asked for grain again, so nobody should have to wait for it. */
    @Test fun aPhotoWhoseGrainIsDamagedOpensSmooth() {
        val entry = developed()
        developGrain(entry)
        val damaged = awaitKept(grainy).scan!!
        onMain { model.closeFrame() }
        damaged.jpeg.writeText("Not a JPEG")
        onMain { model.open(entry) }
        awaitScan(Recipe())
        val kept = awaitKept(Recipe())
        assertEquals(Recipe().format() to Stage.Ready, kept.run { recipe to stage })
        assertFalse(damaged.jpeg.exists())
        assertEquals(3, renders.get())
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
        assertEquals("Too small.", awaitStage(1, Stage.Failed).failure)
        failure = null
        onMain { model.retryFrame(1) }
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

    private val grainy = Recipe(grain = true)

    /** Opens a photo that the queue has developed, and has the editor give it grain. */
    private fun developGrain(entry: QueueFrame): Scan.Ready {
        onMain { model.open(entry) }
        awaitScan(Recipe())
        onMain { model.setGrain(true) }
        return awaitScan(grainy)
    }

    private fun awaitScan(recipe: Recipe): Scan.Ready =
        await { (model.frame?.scan as? Scan.Ready)?.takeIf { it.recipe == recipe } }

    /** Waits until the queue has a scan with [recipe]. */
    private fun awaitKept(recipe: Recipe): QueueFrame =
        await { frame(1)?.takeIf { it.scan?.recipe == recipe.format() } }
}
