package com.camapp.probe.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

private const val MAX = Int.MAX_VALUE

/** RegionRenderTest has the renderer refuse the same, before it develops anything. */
class RegionTest {
    @Test fun canBeOfAnySizeAnywhereBeyondTheCorner() {
        Region(0, 0, 1, 1)
        Region(MAX, MAX, MAX, MAX)
    }

    @Test fun refusesToBeEmpty() {
        for ((width, height) in listOf(0 to 5, 5 to 0, 0 to 0, -5 to 5, 5 to -5, Int.MIN_VALUE to 5)) {
            assertRefused("The region is ${width}x$height, which is empty.") { Region(0, 0, width, height) }
        }
    }

    @Test fun refusesToStartBeforeTheCorner() {
        for ((left, top) in listOf(-1 to 0, 0 to -1, -1 to -1, 0 to Int.MIN_VALUE)) {
            assertRefused("The region starts at $left, $top, outside of any photo.") { Region(left, top, 5, 5) }
        }
    }

    @Test fun fitsAScanUpToItsLastPixel() {
        Region(0, 0, 144, 240).requireFits(144, 240)
        Region(143, 239, 1, 1).requireFits(144, 240)
        Region(100, 200, 44, 40).requireFits(144, 240)
        Region(0, 0, MAX, MAX).requireFits(MAX, MAX)
        Region(MAX - 1, MAX - 1, 1, 1).requireFits(MAX, MAX)
    }

    @Test fun refusesAScanThatItLeaves() {
        for (region in listOf(
            Region(0, 0, 145, 240),
            Region(0, 0, 144, 241),
            Region(140, 0, 5, 5),
            Region(0, 236, 5, 5),
            Region(144, 0, 1, 1),
            Region(0, 240, 1, 1),
            // It would fit if it lay on its side.
            Region(0, 0, 240, 144),
        )) assertLeaves(region, 144, 240)
    }

    /** The far edge of each lies beyond the largest number there is, where a sum would start over below zero. */
    @Test fun refusesAScanEvenIfItsFarEdgeOverflows() {
        for (region in listOf(
            Region(1, 0, MAX, 1),
            Region(0, 1, 1, MAX),
            Region(MAX, MAX, 1, 1),
            Region(MAX, MAX, MAX, MAX),
        )) {
            assertLeaves(region, 144, 240)
            assertLeaves(region, MAX, MAX)
        }
    }

    private fun assertLeaves(region: Region, scanWidth: Int, scanHeight: Int) {
        val (left, top, width, height) = region
        assertRefused(
            "The region of ${width}x$height at $left, $top leaves the photo, which is ${scanWidth}x$scanHeight.",
        ) { region.requireFits(scanWidth, scanHeight) }
    }

    private fun assertRefused(reason: String, attempt: () -> Unit) {
        assertEquals(reason, assertThrows(reason, IllegalArgumentException::class.java) { attempt() }.message)
    }
}
