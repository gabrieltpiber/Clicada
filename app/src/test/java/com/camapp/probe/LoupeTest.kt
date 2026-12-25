package com.camapp.probe

import com.camapp.probe.render.Region
import org.junit.Assert.*
import org.junit.Test

class LoupeTest {
    private val closer = listOf(InspectionMode.Detail, InspectionMode.Grain)

    /** Landscape, portrait, narrower than any region both ways, tiny, odd and a single pixel. */
    private val scans = listOf(4000 to 3000, 3000 to 4000, 4080 to 12, 12 to 4080, 120 to 80, 1001 to 301, 1 to 1)

    @Test fun startsInTheMiddle() {
        assertEquals(Region(1744, 1244, 512, 512), Loupe.at(InspectionMode.Detail, 4000, 3000).region)
        assertEquals(Region(1372, 1872, 256, 256), Loupe.at(InspectionMode.Grain, 3000, 4000).region)
    }

    @Test fun cutsTheRegionToASmallScan() {
        assertEquals(Region(1912, 0, 256, 12), Loupe.at(InspectionMode.Grain, 4080, 12).region)
        assertEquals(Region(0, 1784, 12, 512), Loupe.at(InspectionMode.Detail, 12, 4080).region)
        for (mode in closer) assertEquals(Region(0, 0, 120, 80), Loupe.at(mode, 120, 80).region)
    }

    @Test fun neverLeavesTheScan() {
        val fractions = listOf(-1f, 0f, .001f, .3f, .5f, .999f, 1f, 7f, Float.NaN, Float.POSITIVE_INFINITY)
        for ((width, height) in scans) for (mode in closer) for (fx in fractions) for (fy in fractions) {
            val loupe = Loupe.at(mode, width, height, fx, fy)
            loupe.region.requireFits(width, height)
            for (direction in Direction.entries) loupe.step(direction).region.requireFits(width, height)
        }
        // A saved target can be of anything.
        val lost = LoupeTarget(InspectionMode.Grain, Int.MAX_VALUE, Int.MAX_VALUE)
        assertEquals(Region(3744, 2744, 256, 256), Loupe(lost, 4000, 3000).region)
    }

    @Test fun stepsByHalfARegion() {
        val start = Loupe.at(InspectionMode.Grain, 4000, 3000)
        val (left, top) = start.region
        val moved = Direction.entries.associateWith { start.step(it).region }
        assertEquals(Region(left, top - 128, 256, 256), moved[Direction.Up])
        assertEquals(Region(left, top + 128, 256, 256), moved[Direction.Down])
        assertEquals(Region(left - 128, top, 256, 256), moved[Direction.Left])
        assertEquals(Region(left + 128, top, 256, 256), moved[Direction.Right])
        assertEquals(start, start.step(Direction.Up).step(Direction.Down))
    }

    @Test fun stepsReachEveryEdgeAndStopThere() {
        for ((width, height) in scans) for (mode in closer) for (direction in Direction.entries) {
            var loupe = Loupe.at(mode, width, height)
            var steps = 0
            while (loupe.canStep(direction)) {
                loupe = loupe.step(direction)
                assertTrue("$loupe never ends", ++steps < 1000)
            }
            val region = loupe.region
            val gap = when (direction) {
                Direction.Up -> region.top
                Direction.Down -> height - region.top - region.height
                Direction.Left -> region.left
                Direction.Right -> width - region.left - region.width
            }
            assertEquals("$loupe, $direction", 0, gap)
            assertEquals(region, loupe.step(direction).region)
        }
    }

    /** The target can lie closer to the edge than the middle of a region ever gets. */
    @Test fun theFirstStepOutOfACornerMoves() {
        val corner = Loupe.at(InspectionMode.Detail, 4000, 3000, 0f, 0f)
        assertEquals(Region(0, 0, 512, 512), corner.region)
        assertEquals(Region(256, 0, 512, 512), corner.step(Direction.Right).region)
        assertEquals(Region(0, 256, 512, 512), corner.step(Direction.Down).region)
    }

    @Test fun aTapOnTheOverviewBecomesTheMiddle() {
        val loupe = Loupe.at(InspectionMode.Grain, 4000, 3000).at(.25f, .5f)
        assertEquals(LoupeTarget(InspectionMode.Grain, 1000, 1500), loupe.target)
        assertEquals(Region(872, 1372, 256, 256), loupe.region)
        assertEquals(LoupeTarget(InspectionMode.Grain, 3999, 0), loupe.at(2f, -2f).target)
    }

    @Test fun anotherModeAndBackShowsTheSameRegion() {
        val grain = Loupe.at(InspectionMode.Grain, 4000, 3000, .01f, .99f)
        val detail = grain.copy(target = grain.target.copy(mode = InspectionMode.Detail))
        assertNotEquals(grain.region, detail.region)
        assertEquals(grain.region, detail.copy(target = detail.target.copy(mode = InspectionMode.Grain)).region)
    }

    @Test fun marksTheRegionOnTheOverview() {
        val loupe = Loupe(LoupeTarget(InspectionMode.Grain, 0, 1024), 1024, 2048)
        assertEquals(Marker(0f, .4375f, .25f, .5625f), loupe.marker)
        assertEquals(Marker(0f, 0f, 1f, 1f), Loupe.at(InspectionMode.Detail, 120, 80).marker)
        val end = Loupe.at(InspectionMode.Grain, 3000, 4000, 1f, 1f).marker
        assertEquals(1f to 1f, end.right to end.bottom)
    }

    @Test fun aSavedTargetComesBackTheSame() {
        for (mode in closer) for ((x, y) in listOf(0 to 0, 7 to 8191, 1_000_000_000 to 10, Int.MAX_VALUE to Int.MAX_VALUE)) {
            val target = LoupeTarget(mode, x, y)
            assertEquals(target, LoupeTarget.parse(target.format()))
        }
        assertEquals("Grain@120,340", LoupeTarget(InspectionMode.Grain, 120, 340).format())
    }

    @Test fun refusesWhatIsNotASavedTarget() {
        for (text in listOf(
            "", "Grain", "Grain@", "Grain@1", "Grain@1,", "Grain@,1", "Grain@1,2,3", "Grain@-1,2", "Grain@1,-2",
            "Grain@+1,2", "Grain@01,2", "Grain@1.5,2", "Grain@1, 2", " Grain@1,2", "Grain@1,2\n", "grain@1,2",
            "Frame@1,2", "Macro@1,2", "Grain@2147483648,2", "Grain@2,2147483648",
            "Grain@99999999999999999999,2", "Grain@١,2",
        )) assertNull(text, LoupeTarget.parse(text))
    }
}
