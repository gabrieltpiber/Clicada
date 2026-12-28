package com.camapp.probe

import android.os.PowerManager.THERMAL_STATUS_SEVERE
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.queue.Stage
import com.camapp.probe.render.Look
import org.junit.Assert.*
import org.junit.Test

/** Going back to what an open photo looked like before takes no render, and the queue still hears of it. */
internal class RecentLooksTest : QueuedDarkroom() {
    private val daylight = Recipe()
    private val grainy = Recipe(grain = true)
    private val silver = Recipe(Look.Silver)

    @Test fun goingBackToALookTakesNoRender() {
        val entry = developed()
        val first = openPhoto(entry, daylight)
        val second = choose(silver)
        assertKept(silver, queued = silver, second)
        assertEquals(2, renders.get())

        stuck = entry.original // From here on, no render ever ends.
        for ((recipe, scan) in listOf(daylight to first, silver to second, daylight to first)) {
            val again = choose(recipe)
            assertArrayEquals(scan.jpeg, again.jpeg)
            assertEquals(scan.width to scan.height, again.width to again.height)
            assertKept(recipe, queued = recipe, scan)
        }
        assertEquals(2, renders.get())
        assertNull(onMain { model.unremembered })
    }

    @Test fun turningGrainOffAndOnAgainTakesNoRender() {
        val entry = developed()
        val smooth = openPhoto(entry, daylight)
        val grain = setGrain(true)
        assertKept(grainy, queued = daylight, grain)
        assertEquals(2, renders.get())

        stuck = entry.original
        assertArrayEquals(smooth.jpeg, setGrain(false).jpeg)
        assertKept(daylight, queued = daylight, smooth)
        assertArrayEquals(grain.jpeg, setGrain(true).jpeg)
        assertKept(grainy, queued = daylight, grain)
        assertEquals(2, renders.get())

        // What was kept last is what the photo opens with.
        onMain { model.closeFrame() }
        openPhoto(entry, grainy)
        assertEquals(2, renders.get())
    }

    /** The film was never replaced by another one here, only by Neutral. */
    @Test fun aFilmComesBackAfterAComparisonWasKept() {
        val entry = developed()
        openPhoto(entry, daylight)
        val film = choose(silver)
        onMain { model.compare() }
        awaitScan(Recipe(Look.Neutral))
        onMain { model.choose(Look.Neutral) }
        assertFalse(onMain { model.comparing })
        val before = renders.get()
        assertArrayEquals(film.jpeg, choose(silver).jpeg)
        assertEquals(before, renders.get())
    }

    /** As with a scan that the queue has. */
    @Test fun goingBackNeedsNeitherACoolPhoneNorTheOriginal() {
        val entry = developed()
        val first = openPhoto(entry, daylight)
        val second = choose(silver)
        assertKept(silver, queued = silver, second)

        onMain { phone.thermalStatus = THERMAL_STATUS_SEVERE }
        assertArrayEquals(first.jpeg, choose(daylight).jpeg)
        assertTrue(entry.original.delete())
        assertArrayEquals(second.jpeg, choose(silver).jpeg)
        onMain { model.choose(Look.Midnight) }
        assertTrue(await { model.frame?.scan as? Scan.Failed }.originalMissing)
        assertEquals(2, renders.get())
    }

    @Test fun onlyTheLastFewLooksComeBackWithoutARender() {
        val entry = developed()
        openPhoto(entry, daylight)
        val others = listOf(Look.Silver, Look.Ochre, Look.Portrait, Look.Lagoon).map { Recipe(it) }
        others.forEach { choose(it) }
        assertEquals(5, renders.get())
        assertKept(others[1], queued = others[1], choose(others[1]))
        assertEquals(5, renders.get())
        choose(daylight) // The first of them all.
        assertEquals(6, renders.get())
    }

    /** What is on screen stays, and so does what the queue has. */
    @Test fun memoryPressureForgetsTheLooksFromBefore() {
        val entry = developed()
        openPhoto(entry, daylight)
        val shown = choose(silver)
        assertKept(silver, queued = silver, shown)
        onMain {
            model.onMemoryPressure()
            assertSame(shown, model.frame?.scan)
        }
        choose(daylight)
        assertEquals(3, renders.get())
    }

    @Test fun closingAPhotoForgetsItsLooks() {
        val entry = developed()
        openPhoto(entry, daylight)
        assertKept(silver, queued = silver, choose(silver))
        onMain { model.closeFrame() }
        openPhoto(entry, silver)
        assertEquals(2, renders.get())
        choose(daylight)
        assertEquals(3, renders.get())
    }

    @Test fun openingAnotherPhotoForgetsTheLooksOfTheLastOne() {
        val first = developed()
        capture("CAM_2_1.dng")
        val second = awaitStage(2, Stage.Ready)
        openPhoto(first, daylight)
        assertKept(silver, queued = silver, choose(silver))
        openPhoto(second, daylight)
        assertEquals(3, renders.get())
        choose(silver) // Of the second photo, which never had it.
        assertEquals(4, renders.get())
        openPhoto(first, silver)
        choose(daylight)
        assertEquals(5, renders.get())
    }

    @Test fun deletingAPhotoForgetsItsLooks() {
        val entry = developed()
        openPhoto(entry, daylight)
        choose(silver)
        onMain { model.deleteFrame(entry) }
        val notice = await { model.status as? Notice }
        assertFalse(notice.text, notice.failed)
        onMain { model.develop(entry.negative, daylight) }
        assertTrue(await { model.frame?.scan as? Scan.Failed }.originalMissing)
        assertEquals(2, renders.get())
    }

    private fun openPhoto(entry: QueueFrame, expected: Recipe): Scan.Ready {
        onMain { model.open(entry) }
        await { model.frame?.takeIf { it.negative == entry.negative } }
        return awaitScan(expected)
    }

    private fun choose(recipe: Recipe): Scan.Ready {
        onMain { model.choose(recipe.look) }
        return awaitScan(recipe)
    }

    private fun setGrain(on: Boolean): Scan.Ready {
        onMain { model.setGrain(on) }
        return awaitScan(if (on) grainy else daylight)
    }

    private fun awaitScan(recipe: Recipe): Scan.Ready =
        await { (model.frame?.scan as? Scan.Ready)?.takeIf { it.recipe == recipe } }

    /** Waits until the queue has [scan], made with [recipe], for a frame that it would develop with [queued]. */
    private fun assertKept(recipe: Recipe, queued: Recipe, scan: Scan.Ready) {
        val kept = await { frame(1)?.takeIf { it.scan?.recipe == recipe.format() } }
        assertEquals(queued.format() to Stage.Ready, kept.run { this.recipe to stage })
        assertArrayEquals(scan.jpeg, kept.scan!!.jpeg.readBytes())
    }
}
