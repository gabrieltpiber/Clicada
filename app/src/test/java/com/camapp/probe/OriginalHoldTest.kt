package com.camapp.probe

import org.junit.Assert.*
import org.junit.Test

class OriginalHoldTest {
    private var showing = false
    private val hold = OriginalHold({ showing }) { showing = !showing }

    @Test fun showsTheOriginalOnlyWhileHeld() {
        hold.press()
        assertTrue(showing)
        hold.click() // Comes with the finger going up.
        assertTrue(showing)
        hold.release()
        assertFalse(showing)
    }

    @Test fun staysAwayIfTheComparisonHasEndedMeanwhile() {
        hold.press()
        showing = false // As an edit does.
        hold.release()
        assertFalse(showing)
    }

    @Test fun clicksWithoutAFingerGoBackAndForth() {
        hold.click()
        assertTrue(showing)
        hold.click()
        assertFalse(showing)
    }

    private enum class View { Print, Neutral, Original }

    /** Each comparison goes back to the print if it is on already, and otherwise takes the place of the other. */
    private var view = View.Neutral
    private fun compare(other: View) { view = if (view == other) View.Print else other }
    private val holdOverNeutral = OriginalHold(
        showing = { view == View.Original },
        comparingNeutral = { view == View.Neutral },
        compareNeutral = { compare(View.Neutral) },
        toggle = { compare(View.Original) },
    )

    @Test fun goesBackToTheComparisonThatItBeganIn() {
        for (before in listOf(View.Neutral, View.Print)) {
            view = before
            holdOverNeutral.press()
            assertEquals(View.Original, view)
            holdOverNeutral.click()
            holdOverNeutral.release()
            assertEquals(before, view)
        }
    }

    @Test fun leavesWhateverTookThePlaceOfTheOriginal() {
        holdOverNeutral.press()
        view = View.Print
        holdOverNeutral.release()
        assertEquals(View.Print, view)
    }

    @Test fun aFingerEndsWhatAClickBegan() {
        hold.click()
        hold.press()
        assertTrue(showing)
        hold.release()
        assertFalse(showing)
        hold.release() // Cancelled once it was over.
        assertFalse(showing)
    }
}
