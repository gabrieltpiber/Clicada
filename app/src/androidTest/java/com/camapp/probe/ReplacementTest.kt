package com.camapp.probe

import androidx.lifecycle.SavedStateHandle
import com.camapp.probe.queue.Stage
import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.Look
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** A photo in Black Sun can't go back to it, so nothing may take that look away unasked. */
internal class ReplacementTest : QueuedDarkroom() {
    private val tuned = Adjustments(stops = 1f, kelvin = 5000, glow = .5f, lift = -.5f)
    private val blackSun = Recipe(Look.BlackSun, adjustments = tuned)
    private val ortho = Recipe(Look.Ortho, adjustments = tuned)
    private val neutral = Recipe(Look.Neutral)

    @Test fun anotherLookWaitsUntilItIsConfirmed() {
        val film = openBlackSun()
        onMain {
            model.choose(Look.Ortho)
            assertEquals(ortho, model.replacement)
            assertSame(film, model.frame?.scan)
            model.confirmReplacement()
            assertNull(model.replacement)
        }
        awaitScan(ortho)
        await { frame(1)?.takeIf { it.recipe == ortho.format() } }

        // Ortho can be picked again, so there is nothing to ask.
        onMain {
            model.choose(Look.Silver)
            assertNull(model.replacement)
        }
        awaitScan(Recipe(Look.Silver, adjustments = tuned))
    }

    @Test fun cancellingKeepsThePhotoAsItIs() {
        val film = openBlackSun()
        val before = renders.get()
        onMain {
            model.choose(Look.Ortho)
            model.cancelReplacement()
            assertNull(model.replacement)
            model.confirmReplacement() // Too late.
            assertSame(film, model.frame?.scan)
        }
        assertEquals(before, renders.get())
        assertEquals(blackSun.format(), queuedRecipe())
    }

    @Test fun changesWithinTheLookDoNotAsk() {
        openBlackSun()
        onMain {
            model.choose(Look.BlackSun)
            model.setGrain(true)
            assertNull(model.replacement)
        }
        awaitScan(blackSun.copy(grain = true))
        onMain {
            model.resetAdjustments()
            assertNull(model.replacement)
        }
        awaitScan(Recipe(Look.BlackSun, grain = true))
    }

    @Test fun afterAFailureOnlyNeutralAsks() {
        val film = openBlackSun()
        val negative = onMain { model.frame!!.negative }
        failure = IllegalArgumentException("Too small.")
        onMain { model.setGrain(true) }
        awaitFailure()
        onMain {
            model.develop(negative, model.frame!!.recipe)
            assertTrue(model.frame?.scan is Scan.Developing)
            assertNull(model.replacement)
        }
        awaitFailure()
        onMain {
            model.develop(negative, model.frame!!.recipe.simpler!!)
            assertNull(model.replacement)
            assertSame(film, model.frame?.scan)
            model.resetAdjustments()
        }

        awaitFailure()
        onMain {
            model.develop(negative, model.frame!!.recipe.simpler!!)
            assertEquals(neutral, model.replacement)
            assertEquals(Recipe(Look.BlackSun), model.frame?.recipe)
            failure = null
            model.confirmReplacement()
        }
        awaitScan(neutral)
    }

    @Test fun keepingTheNeutralOfAComparisonAsks() {
        val film = openBlackSun()
        onMain {
            model.compare()
            assertNull(model.replacement)
        }
        val compared = awaitScan(neutral)
        onMain {
            model.choose(Look.Neutral)
            assertEquals(neutral, model.replacement)
            assertTrue(model.comparing)
            model.cancelReplacement()
            assertTrue(model.comparing)
            model.compare()
            assertSame(film, model.frame?.scan)

            model.compare()
            model.choose(Look.Neutral)
            model.confirmReplacement()
            assertFalse(model.comparing)
            assertSame(compared, model.frame?.scan)
        }
        await { frame(1)?.takeIf { it.recipe == neutral.format() } }
    }

    @Test fun anotherFilmDuringAComparisonKeepsTheAdjustments() {
        openBlackSun()
        onMain {
            model.compare()
            model.choose(Look.Ortho)
            assertEquals(ortho, model.replacement)
            model.confirmReplacement()
            assertFalse(model.comparing)
        }
        awaitScan(ortho)
    }

    @Test fun tryingAFailedComparisonAgainDoesNotAsk() {
        openBlackSun()
        failure = IllegalArgumentException("Too small.")
        onMain { model.compare() }
        awaitFailure()
        failure = null
        onMain {
            model.frame!!.let { model.develop(it.negative, it.recipe) }
            assertNull(model.replacement)
            assertTrue(model.comparing)
        }
        awaitScan(neutral)
    }

    @Test fun aRequestDoesNotOutliveItsPhoto() {
        openBlackSun()
        capture("CAM_2_1.dng")
        val second = awaitStage(2, Stage.Waiting).negative
        onMain {
            model.choose(Look.Ortho)
            model.develop(second, Recipe())
            assertNull(model.replacement)
            model.confirmReplacement()
            assertEquals(second to Recipe(), model.frame?.let { it.negative to it.recipe })
        }
        onMain {
            model.develop(frame(1)!!.negative, blackSun)
            model.choose(Look.Ortho)
            assertEquals(ortho, model.replacement)
            model.closeFrame()
            assertNull(model.replacement)
            model.confirmReplacement()
            assertNull(model.frame)
        }
        assertEquals(blackSun.format(), queuedRecipe())
    }

    @Test fun withoutItsOriginalThePhotoKeepsItsScan() {
        val film = openBlackSun()
        onMain { model.choose(Look.Ortho) }
        assertTrue(File(originals, "CAM_1_1.dng").delete()) // While the question is on screen.
        onMain {
            model.confirmReplacement()
            assertKept(film)

            model.choose(Look.Ortho)
            assertNull(model.replacement)
            assertKept(film)
        }
        assertEquals(blackSun.format(), queuedRecipe())
    }

    @Test fun processDeathDropsTheRequest() {
        val saved = SavedStateHandle()
        model = darkroom(saved)
        openBlackSun()
        onMain { model.choose(Look.Ortho) }
        closeDarkrooms()

        model = darkroom(saved)
        awaitScan(blackSun)
        onMain {
            assertNull(model.replacement)
            model.confirmReplacement()
            assertEquals(blackSun, model.frame?.recipe)
        }
    }

    /** [film] is still on screen, and the status line says why. */
    private fun assertKept(film: Scan.Ready) {
        assertSame(film, model.frame?.scan)
        val notice = model.status as Notice
        assertTrue(notice.text, notice.failed && notice.text.startsWith("Original unavailable"))
    }

    /** Opens a photo that was saved in Black Sun with adjustments. */
    private fun openBlackSun(): Scan.Ready {
        capture("CAM_1_1.dng")
        val entry = awaitStage(1, Stage.Waiting)
        runBlocking { queue.develop(entry.original, blackSun.format()) }
        onMain { model.open(entry) }
        return awaitScan(blackSun)
    }

    private fun awaitScan(recipe: Recipe): Scan.Ready =
        await { (model.frame?.scan as? Scan.Ready)?.takeIf { it.recipe == recipe } }

    private fun awaitFailure() = await { model.frame?.scan as? Scan.Failed }

    private fun queuedRecipe() = runBlocking { queue.frames.first().single { it.number == 1L }.recipe }
}
