package com.camapp.probe

import com.camapp.probe.render.Look
import org.junit.Assert.*
import org.junit.Test

class RecentScansTest {
    private val scans = RecentScans(maxScans = 3, maxBytes = 100)

    @Test fun findsTheJpegOfExactlyThatRecipe() {
        val smooth = keep(Recipe(), 10)
        val grainy = keep(Recipe(grain = true), 10)
        assertSame(smooth, scans[Recipe()])
        assertSame(grainy, scans[Recipe(grain = true)])
        assertNull(scans[Recipe(Look.Silver)])
    }

    @Test fun theOneUsedLongestAgoMakesWay() {
        for (look in listOf(Look.Silver, Look.Ochre, Look.Portrait)) keep(Recipe(look), 10)
        scans[Recipe(Look.Silver)]
        keep(Recipe(Look.Midnight), 10)
        assertKept(Look.Silver, Look.Portrait, Look.Midnight)
    }

    @Test fun asManyMakeWayAsTheBytesTake() {
        keep(Recipe(Look.Silver), 40)
        keep(Recipe(Look.Ochre), 60) // Just fits.
        assertKept(Look.Silver, Look.Ochre)
        keep(Recipe(Look.Portrait), 41)
        assertKept(Look.Portrait)
    }

    @Test fun oneThatIsTooLargeLeavesTheOthersAlone() {
        keep(Recipe(Look.Silver), 40)
        keep(Recipe(Look.Ochre), 101)
        assertKept(Look.Silver)
    }

    @Test fun aNewJpegReplacesTheOneOfTheSameRecipe() {
        keep(Recipe(Look.Silver), 60)
        val last = keep(Recipe(Look.Silver), 60)
        assertSame(last, scans[Recipe(Look.Silver)])
        keep(Recipe(Look.Ochre), 40) // Fits, as the first one no longer counts.
        assertKept(Look.Silver, Look.Ochre)
    }

    @Test fun forgetsEverything() {
        keep(Recipe(Look.Silver), 10)
        scans.clear()
        assertKept()
    }

    private fun keep(recipe: Recipe, bytes: Int) = ByteArray(bytes).also { scans.keep(recipe, it) }

    private fun assertKept(vararg looks: Look) =
        assertEquals(looks.toSet(), Look.entries.filterTo(mutableSetOf()) { scans[Recipe(it)] != null })
}
