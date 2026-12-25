package com.camapp.probe

import android.net.Uri
import android.os.PowerManager.THERMAL_STATUS_CRITICAL
import android.os.PowerManager.THERMAL_STATUS_NONE
import android.os.PowerManager.THERMAL_STATUS_SEVERE
import android.os.SystemClock
import androidx.lifecycle.SavedStateHandle
import com.camapp.probe.queue.Stage
import com.camapp.probe.render.ChartDng
import com.camapp.probe.render.Look
import com.camapp.probe.resources.COOLING_MS
import com.camapp.probe.resources.Heat
import java.io.File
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
}
