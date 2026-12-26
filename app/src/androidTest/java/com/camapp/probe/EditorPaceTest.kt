package com.camapp.probe

import android.os.PowerManager.THERMAL_STATUS_MODERATE
import android.os.PowerManager.THERMAL_STATUS_NONE
import android.os.PowerManager.THERMAL_STATUS_SEVERE
import android.os.SystemClock
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.render.Look
import com.camapp.probe.resources.COOLING_MS
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

/** How an open photo minds the heat of the phone, and says how far it is. */
internal class EditorPaceTest : QueuedDarkroom() {
    /** What the open photo says of its render. */
    private val progress get() = (model.frame?.scan as? Scan.Developing)?.progress

    @Test fun anOpenPhotoGetsMoreThreadsThanTheQueueUnlessThePhoneIsWarm() {
        openDeveloped()
        onMain { model.choose(Look.Silver) }
        awaitScan(Recipe(Look.Silver))
        onMain {
            phone.thermalStatus = THERMAL_STATUS_MODERATE // The gate only knows once it looks.
            model.choose(Look.Midnight)
        }
        awaitScan(Recipe(Look.Midnight))
        assertEquals(listOf(3, 5, 3), paces.map { it.threads })
    }

    @Test fun nothingBeginsOnAPhoneThatIsTooWarm() {
        val entry = openDeveloped()
        val silver = Recipe(Look.Silver)
        onMain {
            phone.thermalStatus = THERMAL_STATUS_SEVERE
            model.choose(Look.Silver)
        }
        assertTooWarm()
        assertEquals(1, renders.get())

        // What was developed before can still be looked at.
        onMain {
            model.closeFrame()
            model.open(entry)
        }
        awaitScan(Recipe())

        onMain { model.choose(Look.Silver) }
        assertTooWarm()
        coolDown()
        onMain { model.frame!!.let { model.develop(it.negative, it.recipe) } }
        awaitScan(silver)
        assertEquals(2, renders.get())
    }

    @Test fun aRenderStopsOnceThePhoneIsTooWarm() {
        val entry = openDeveloped()
        stuck = entry.original
        onMain { model.setGrain(true) }
        await { paces.getOrNull(1) }.onProgress(1, 4)
        await { progress }
        onMain {
            phone.thermalStatus = THERMAL_STATUS_SEVERE
            model.onMemoryPressure()
        }
        assertTooWarm()
        assertNull(onMain { progress })

        stuck = null
        coolDown()
        onMain { model.frame!!.let { model.develop(it.negative, it.recipe) } }
        awaitScan(Recipe(grain = true))
    }

    @Test fun leavingTheAppStopsTheRenderUntilItIsBack() {
        val entry = openDeveloped()
        stuck = entry.original
        onMain { model.setGrain(true) }
        val stopped = await { paces.getOrNull(1) }
        stopped.onProgress(1, 4)
        await { progress }
        onMain {
            model.setVisible(false)
            assertNull(progress)
        }
        stuck = null
        stopped.onProgress(2, 4)
        SystemClock.sleep(300) // Long enough to be done, if it was going to.
        assertEquals(Recipe(grain = true), onMain { model.frame?.recipe })
        assertTrue(onMain { model.frame?.scan is Scan.Developing })
        assertNull(onMain { progress })
        assertEquals(2, renders.get())

        show()
        awaitScan(Recipe(grain = true))
        assertEquals(3, renders.get())
    }

    @Test fun nothingBeginsUntilTheAppIsBackAndThenOnlyIfThePhoneAllowsIt() {
        openDeveloped()
        onMain {
            model.setVisible(false)
            model.choose(Look.Silver)
        }
        SystemClock.sleep(300)
        assertEquals(1, renders.get())
        onMain {
            phone.thermalStatus = THERMAL_STATUS_SEVERE // Nobody was watching.
            model.setVisible(true)
        }
        assertTooWarm()
        assertEquals(1, renders.get())
    }

    @Test fun saysHowFarTheRenderIsUntilItIsDone() {
        val entry = openDeveloped()
        stuck = entry.original
        onMain {
            model.setGrain(true)
            assertNull(progress)
        }
        val grain = await { paces.getOrNull(1) }
        for (done in 1..3) {
            grain.onProgress(done, 4)
            assertEquals(RenderProgressState(done, 4), await { progress?.takeIf { it.done == done } })
        }
        stuck = null
        awaitScan(Recipe(grain = true))
        assertNull(onMain { progress })
    }

    @Test fun aRenderThatWasDroppedNoLongerSaysHowFarItIs() {
        val entry = openDeveloped()
        stuck = entry.original
        onMain { model.setGrain(true) }
        val dropped = await { paces.getOrNull(1) }
        dropped.onProgress(1, 4)
        await { progress }
        onMain {
            model.choose(Look.Silver)
            assertNull(progress)
        }
        val next = await { paces.getOrNull(2) }
        dropped.onProgress(2, 4)
        instrumentation.waitForIdleSync()
        assertNull(onMain { progress })

        next.onProgress(1, 2)
        assertEquals(RenderProgressState(1, 2), await { progress })
        onMain {
            model.closeFrame()
            assertNull(progress)
        }
        next.onProgress(2, 2)
        instrumentation.waitForIdleSync()
        assertNull(onMain { progress })
    }

    @Test fun aRenderThatFailsNoLongerSaysHowFarItIs() {
        val entry = openDeveloped()
        stuck = entry.original
        failure = IOException()
        onMain { model.setGrain(true) }
        await { paces.getOrNull(1) }.onProgress(1, 4)
        await { progress }
        stuck = null
        assertEquals("The file couldn't be read.", awaitFailure().reason)
        assertNull(onMain { progress })
    }

    /** Opens a photo with the scan that the queue has made of it, which was the first render. */
    private fun openDeveloped(): QueueFrame {
        val entry = developed()
        onMain { model.open(entry) }
        awaitScan(Recipe())
        return entry
    }

    private fun assertTooWarm() {
        val reason = awaitFailure().reason
        assertTrue(reason, "too warm" in reason)
    }

    private fun awaitFailure() = await { model.frame?.scan as? Scan.Failed }

    private fun awaitScan(recipe: Recipe): Scan.Ready =
        await { (model.frame?.scan as? Scan.Ready)?.takeIf { it.recipe == recipe } }

    /** Lets the minute without heat pass. */
    private fun coolDown() = onMain {
        phone.thermalStatus = THERMAL_STATUS_NONE
        model.onMemoryPressure()
        phone.uptime += COOLING_MS
    }
}
