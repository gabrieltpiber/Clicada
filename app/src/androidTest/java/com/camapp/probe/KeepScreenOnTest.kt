package com.camapp.probe

import android.app.Dialog
import android.graphics.Bitmap
import android.os.PowerManager.THERMAL_STATUS_NONE
import android.os.PowerManager.THERMAL_STATUS_SEVERE
import android.os.SystemClock
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composition
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import com.camapp.probe.queue.Stage
import com.camapp.probe.render.Look
import com.camapp.probe.resources.COOLING_MS
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** When the screen stays on. The window is never shown, and the app's own activity and photos stay out of this. */
internal class KeepScreenOnTest : QueuedDarkroom() {
    private val composing = CoroutineScope(SupervisorJob() + Dispatchers.Main + NoWaitForFrames)
    private val screens = mutableListOf<Screen>()
    private var shooting by mutableStateOf(false)

    /** Whether parts for the microscope don't end until this changes. */
    @Volatile private var held = false

    /** What the next parts throw instead of returning their pixels. */
    @Volatile private var partFailure: Throwable? = null

    @After fun stopComposing() {
        held = false
        onMain { screens.toList().forEach(::close) }
        runBlocking { composing.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun staysOnWhileTheOpenPhotoDevelops() {
        pauseQueue() // Or it could begin once the photo is closed.
        val original = capture("CAM_1_1.dng")
        val entry = awaitStage(1, Stage.Waiting)
        stuck = original
        show()
        val window = openWindow()
        assertFalse(onMain { window.staysOn })

        onMain { model.open(entry) }
        window.awaitScreen(on = true)
        stuck = null
        await { model.frame?.scan as? Scan.Ready }
        window.awaitScreen(on = false)

        stuck = original
        onMain { model.setGrain(true) }
        window.awaitScreen(on = true)
        onMain { model.setVisible(false) }
        window.awaitScreen(on = false)
        assertTrue(onMain { model.frame?.scan is Scan.Developing })
        show()
        window.awaitScreen(on = true)
        stuck = null
        await { model.frame?.scan as? Scan.Ready }
        window.awaitScreen(on = false)

        stuck = original
        onMain { model.choose(Look.Silver) }
        window.awaitScreen(on = true)
        failure = IOException()
        stuck = null
        await { model.frame?.scan as? Scan.Failed }
        window.awaitScreen(on = false)
        failure = null

        stuck = original
        onMain { model.choose(Look.Midnight) }
        window.awaitScreen(on = true)
        onMain { model.closeFrame() }
        window.awaitScreen(on = false)
    }

    @Test fun turnsOffOnceThePhoneIsTooWarmForTheOpenPhoto() {
        val original = capture("CAM_1_1.dng")
        val entry = awaitStage(1, Stage.Waiting)
        stuck = original
        onMain { model.open(entry) }
        show()
        val window = openWindow()
        window.awaitScreen(on = true)
        overheat()
        window.awaitScreen(on = false)
    }

    @Test fun staysOnWhileTheMicroscopeWaits() {
        model = darkroom(developPart = { _, _, region, checkActive ->
            while (held) {
                checkActive()
                SystemClock.sleep(10)
            }
            partFailure?.let { throw it }
            Bitmap.createBitmap(region.width, region.height, Bitmap.Config.ARGB_8888)
        })
        capture("CAM_1_1.dng")
        val entry = awaitStage(1, Stage.Waiting)
        onMain { model.open(entry) }
        await { model.frame?.scan as? Scan.Ready }
        show()
        val window = openWindow()
        assertFalse(onMain { window.staysOn })

        held = true
        onMain { model.inspect(InspectionMode.Detail) }
        window.awaitScreen(on = true)
        onMain { model.setVisible(false) }
        window.awaitScreen(on = false)
        show()
        window.awaitScreen(on = true)
        held = false
        await { model.inspector.view?.takeIf { it.outcome == Inspection.Outcome.Ready } }
        window.awaitScreen(on = false)

        held = true
        onMain { model.inspector.compare() }
        window.awaitScreen(on = true)
        partFailure = IOException()
        held = false
        await { model.inspector.view?.outcome as? Inspection.Outcome.Failed }
        window.awaitScreen(on = false)

        held = true
        onMain { model.inspector.retry() }
        window.awaitScreen(on = true)
        overheat()
        window.awaitScreen(on = false)
    }

    @Test fun staysOnWhileTheQueueDevelops() {
        show()
        val window = openWindow()
        stuck = File(originals, "CAM_1_1.dng")
        capture("CAM_1_1.dng")
        window.awaitScreen(on = true)

        onMain { model.setVisible(false) }
        window.awaitScreen(on = false)
        show()
        window.awaitScreen(on = true)

        onMain { model.pauseQueue() }
        window.awaitScreen(on = false)
        onMain { model.resumeQueue() }
        window.awaitScreen(on = true)

        setLowMemory(true)
        window.awaitScreen(on = false)
        setLowMemory(false)
        window.awaitScreen(on = true)

        overheat()
        window.awaitScreen(on = false)
        coolDown()
        window.awaitScreen(on = true)

        stuck = null
        awaitStage(1, Stage.Ready)
        window.awaitScreen(on = false)

        stuck = File(originals, "CAM_2_1.dng")
        capture("CAM_2_1.dng")
        window.awaitScreen(on = true)
        failure = IOException()
        stuck = null
        awaitStage(2, Stage.Failed)
        window.awaitScreen(on = false)
    }

    /** Not even for a moment, which [awaitScreen] could miss. */
    @Test fun staysOffIfNothingHasToBeRendered() {
        val entry = developed()
        val window = openWindow()
        window.awaitScreen(on = false)
        val changes = recordDeveloping()
        onMain { model.open(entry) }
        await { model.frame?.scan as? Scan.Ready } // From the queue's scan.
        assertEquals(listOf(false), changes)

        overheat()
        onMain { model.choose(Look.Silver) }
        assertFalse(await { model.frame?.scan as? Scan.Failed }.originalMissing)
        assertEquals(listOf(false), changes)
        window.awaitScreen(on = false)

        // A quick render doesn't go unnoticed.
        coolDown()
        onMain { model.choose(Look.Midnight) }
        await { model.frame?.scan as? Scan.Ready }
        assertEquals(listOf(false, true, false), changes)

        assertTrue(entry.original.delete())
        onMain { model.choose(Look.Ochre) }
        assertTrue(await { model.frame?.scan as? Scan.Failed }.originalMissing)
        assertEquals(listOf(false, true, false), changes)
        window.awaitScreen(on = false)
    }

    /** After a storage error, a frame still counts as developing though nothing works on it. */
    @Test fun aStorageProblemOnlyKeepsItOnWhileTheQueueRecovers() {
        show()
        val window = openWindow()
        val changes = recordDeveloping()
        val sql = database.openHelper.writableDatabase
        sql.execSQL(
            "CREATE TRIGGER broken BEFORE UPDATE ON frames WHEN OLD.stage = 'Developing' " +
                "BEGIN SELECT RAISE(ABORT, 'Broken'); END",
        )
        val original = capture("CAM_1_1.dng")
        await { model.queueProblem.value.takeIf { it == QueueProblem.Storage } }
        awaitStage(1, Stage.Developing)
        window.awaitScreen(on = false)

        // Storage still fails, so the worker gets no further than its first look at the queue.
        onMain {
            model.retryQueue()
            assertNull(model.queueProblem.value)
        }
        await { model.queueProblem.value.takeIf { it == QueueProblem.Storage } }
        assertEquals(Stage.Developing, onMain { frame(1)?.stage })
        assertEquals(listOf(false, true, false), changes)
        window.awaitScreen(on = false)

        sql.execSQL("DROP TRIGGER broken")
        stuck = original
        onMain { model.retryQueue() }
        window.awaitScreen(on = true)
        stuck = null
        awaitStage(1, Stage.Ready)
        window.awaitScreen(on = false)
        assertEquals(listOf(false, true, false, true, false), changes)
    }

    @Test fun staysOnWhileTheCameraTakesAPhoto() {
        val window = openWindow()
        assertFalse(onMain { window.staysOn })
        onMain { shooting = true }
        window.awaitScreen(on = true)
        onMain { shooting = false }
        window.awaitScreen(on = false)
    }

    /** The darkroom and its render outlive the window that a rotation replaces. */
    @Test fun aRotationHandsOverToTheNextWindow() {
        show()
        stuck = File(originals, "CAM_1_1.dng")
        capture("CAM_1_1.dng")
        val before = openWindow()
        before.awaitScreen(on = true)
        onMain { close(screens.single()) }
        assertFalse(onMain { before.staysOn })

        openWindow().awaitScreen(on = true)
        assertFalse(onMain { before.staysOn })
        assertEquals(1, renders.get())
    }

    /** What [openWindow] has made, to [close] again. */
    private class Screen(val composition: Composition, val recomposer: Recomposer)

    /** Call it on the main thread. */
    private fun close(screen: Screen) {
        screens -= screen
        screen.composition.dispose()
        screen.recomposer.cancel()
    }

    /** A window that is never shown, with nothing in it but what is tested, as the activity has it. */
    private fun openWindow(): Window = onMain {
        val window = Dialog(instrumentation.targetContext).window!!
        val recomposer = Recomposer(composing.coroutineContext)
        composing.launch { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        screens += Screen(composition, recomposer)
        composition.setContent {
            val developing by model.developing.collectAsState()
            KeepScreenOn(window, keepOn = shooting || developing)
        }
        window
    }

    /** What [DarkroomModel.developing] is now, and then each change of it, however short. */
    private fun recordDeveloping(): List<Boolean> {
        val changes = CopyOnWriteArrayList<Boolean>()
        // Unconfined, so that it runs within each change instead of only finding the last one.
        background.launch(Dispatchers.Unconfined) { model.developing.collect { changes += it } }
        return changes
    }

    private val Window.staysOn get() = attributes.flags and FLAG_KEEP_SCREEN_ON != 0

    private fun Window.awaitScreen(on: Boolean) {
        await {
            Snapshot.sendApplyNotifications() // Which Compose only does by itself for a view.
            (staysOn == on).takeIf { it }
        }
    }

    private fun pauseQueue() {
        onMain { model.pauseQueue() }
        await { model.queuePaused.value.takeIf { it } }
    }

    private fun overheat() = onMain {
        phone.thermalStatus = THERMAL_STATUS_SEVERE
        model.onMemoryPressure() // Has the gate look.
    }

    private fun coolDown() = onMain {
        phone.thermalStatus = THERMAL_STATUS_NONE
        model.onMemoryPressure()
        phone.uptime += COOLING_MS
        model.onMemoryPressure()
    }

    private fun setLowMemory(low: Boolean) = onMain {
        phone.lowMemory = low
        model.onMemoryPressure()
    }

    /** Recomposes at once, whether or not the display draws. */
    private object NoWaitForFrames : MonotonicFrameClock {
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R = onFrame(System.nanoTime())
    }

    private class NoNodes : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }
}
