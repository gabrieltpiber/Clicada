package com.camapp.probe.render

import android.graphics.Bitmap
import java.io.File
import java.util.concurrent.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Takes regions of negatives through the real engine. Its own tests try more of them, and every orientation. */
class RegionRenderTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun showsWhatTheWholeScanHasThere() {
        for (orientation in listOf(1, 6)) {
            val file = write(chart(orientation))
            for (look in Look.entries) {
                assertRegionsMatch("$look in orientation $orientation", file, look, grain = false)
            }
        }
    }

    @Test fun showsTheWholeScanInARegionOfItsSize() {
        val wide = write(chart(orientation = 6))
        val narrow = write(sliver(orientation = 6))
        for ((file, look, grain) in listOf(
            Triple(wide, Look.Neutral, false),
            Triple(wide, Look.NightCity, false),
            Triple(narrow, Look.Tungsten, true),
        )) {
            val full = NeutralRenderer.render(file, look, grain, ADJUSTED)
            val region = Region(0, 0, full.width, full.height)
            val part = NeutralRenderer.renderRegion(file, look, grain, ADJUSTED, region)
            assertEquals("$look", full.width to full.height, part.width to part.height)
            assertArrayEquals("$look", full.pixels(), part.pixels())
        }
    }

    @Test fun showsTheCrystalsOfTheWholeScan() {
        for (orientation in listOf(1, 6)) {
            val file = write(sliver(orientation))
            for (look in listOf(Look.Tungsten, Look.NightCity, Look.BlackSun)) {
                assertRegionsMatch("Grain of $look in orientation $orientation", file, look, grain = true)
            }
        }
        // Both renders could have left out the crystals.
        val file = write(sliver(orientation = 1))
        val region = Region(left = 1000, top = 0, width = 40, height = SLIVER)
        val (smooth, grainy) = listOf(false, true).map { grain ->
            NeutralRenderer.renderRegion(file, Look.Tungsten, grain, region = region)
        }
        assertFalse("There is no grain", grainy.sameAs(smooth))
    }

    /** Regions are what the microscope shows, so they have to be balanced like the whole photo. */
    @Test fun balancesRegionsAsShotLikeTheWholeScan() {
        val asShot = ADJUSTED.copy(kelvin = Adjustments.AS_SHOT_BALANCE)
        for (orientation in listOf(1, 6)) {
            val smooth = write(chart(orientation, ChartDng.GREENISH))
            val grainy = write(sliver(orientation, ChartDng.GREENISH))
            assertRegionsMatch("As shot in orientation $orientation", smooth, Look.Daylight, grain = false, asShot)
            assertRegionsMatch("Grain as shot in orientation $orientation", grainy, Look.Daylight, grain = true, asShot)
        }
    }

    /** The neutral scan ignores both, whether it is whole or not. */
    @Test fun leavesGrainAndAdjustmentsOutOfANeutralRegion() {
        val file = write(chart(orientation = 6))
        val region = Region(left = 50, top = 60, width = 40, height = 70)
        val plain = NeutralRenderer.renderRegion(file, Look.Neutral, region = region)
        assertTrue(plain.sameAs(NeutralRenderer.renderRegion(file, Look.Neutral, grain = true, ADJUSTED, region)))
    }

    @Test fun refusesRegionsThatAreEmptyOrStartOutside() {
        for ((left, top, width, height) in listOf(
            listOf(0, 0, 0, 5),
            listOf(0, 0, 5, 0),
            listOf(0, 0, -5, 5),
            listOf(-1, 0, 5, 5),
            listOf(0, Int.MIN_VALUE, 5, 5),
        )) {
            assertThrows(IllegalArgumentException::class.java) { Region(left, top, width, height) }
        }
    }

    /** Turned upright, the scan is 144 pixels wide and 240 high. */
    @Test fun refusesRegionsThatLeaveTheScan() {
        val file = write(chart(orientation = 6))
        for (look in listOf(Look.Neutral, Look.Tungsten)) {
            for (region in listOf(
                Region(0, 0, 145, 240),
                Region(0, 0, 144, 241),
                Region(140, 0, 5, 5),
                Region(0, 236, 5, 5),
                Region(144, 240, 1, 1),
                // It would fit the scan if it lay on its side.
                Region(0, 0, 240, 144),
                Region(1, 1, Int.MAX_VALUE, Int.MAX_VALUE),
                Region(Int.MAX_VALUE, Int.MAX_VALUE, 1, 1),
            )) {
                assertLeaves("144x240", file, look, grain = false, region)
            }
            // The renderer still works, up to the last pixel.
            NeutralRenderer.renderRegion(file, look, region = Region(143, 239, 1, 1))
        }
    }

    /** Reading the file for the seed of its crystals would already call back. */
    @Test fun refusesARegionBeforeReadingTheSeedOfItsCrystals() {
        val file = write(sliver(orientation = 1))
        val length = ChartDng.CROP_WIDTH * 51
        for (region in listOf(
            Region(0, 0, length + 1, SLIVER),
            Region(length, 0, 1, 1),
            Region(0, SLIVER, 1, 1),
            Region(0, 0, SLIVER, length),
        )) {
            assertLeaves("${length}x$SLIVER", file, Look.Tungsten, grain = true, region)
        }
        // The same photo does get crystals, up to the last pixel.
        var checks = 0
        val last = Region(length - 1, SLIVER - 1, 1, 1)
        NeutralRenderer.renderRegion(file, Look.Tungsten, grain = true, region = last) { checks++ }
        assertTrue("Nothing called back", checks > 0)
    }

    @Test fun refusesGrainInARegionOfATinyPhoto() {
        val file = write(chart(orientation = 1))
        val refusal = assertThrows(IllegalArgumentException::class.java) {
            NeutralRenderer.renderRegion(file, Look.Tungsten, grain = true, region = Region(0, 0, 9, 9))
        }
        assertEquals("The photo is 240x144. Film grain needs 1000 pixels on the long side.", refusal.message)
    }

    @Test fun stopsWhenTheCallerGivesUp() {
        val wide = write(chart(orientation = 6))
        val narrow = write(sliver(orientation = 6))
        for ((file, look, grain) in listOf(
            Triple(wide, Look.Neutral, false),
            Triple(wide, Look.NightCity, false),
            Triple(narrow, Look.Tungsten, true),
        )) {
            val region = Region(0, 0, width = SLIVER, height = 70)
            var checks = 0
            NeutralRenderer.renderRegion(file, look, grain, region = region) { checks++ }
            // With crystals, the last checks depend on how the threads share them.
            for (last in setOf(1, (checks + 1) / 2)) {
                val reason = CancellationException()
                var count = 0
                val thrown = assertThrows("$look at $last", CancellationException::class.java) {
                    NeutralRenderer.renderRegion(file, look, grain, region = region) {
                        if (++count == last) throw reason
                    }
                }
                assertSame(reason, thrown)
                assertEquals("$look went on", last, count)
            }
        }
    }

    /** Expects a refusal that names the [size] of the scan, before anything calls back. */
    private fun assertLeaves(size: String, file: File, look: Look, grain: Boolean, region: Region) {
        var checks = 0
        val refusal = assertThrows("$region", IllegalArgumentException::class.java) {
            NeutralRenderer.renderRegion(file, look, grain, region = region) { checks++ }
        }
        val (left, top, width, height) = region
        assertEquals(
            "The region of ${width}x$height at $left, $top leaves the photo, which is $size.",
            refusal.message,
        )
        assertEquals("$look had begun on $region", 0, checks)
    }

    /** Compares regions in the corners, the middle, and across the seams between bands and blocks of 64. */
    private fun assertRegionsMatch(
        what: String,
        file: File,
        look: Look,
        grain: Boolean,
        adjustments: Adjustments = ADJUSTED,
    ) {
        val whole = NeutralRenderer.render(file, look, grain, adjustments)
        val width = minOf(whole.width, 37)
        val height = minOf(whole.height, 29)
        val right = whole.width - width
        val bottom = whole.height - height
        val regions = listOf(
            0 to 0,
            right to 0,
            0 to bottom,
            right to bottom,
            right / 2 to bottom / 2,
            minOf(right, 50) to minOf(bottom, 50),
        ).map { (left, top) -> Region(left, top, width, height) } + listOf(
            Region(whole.width - 1, whole.height - 1, 1, 1),
            Region(0, whole.height / 2, whole.width, 1),
            Region(whole.width / 2, 0, 1, whole.height),
        )
        for (region in regions) {
            val part = NeutralRenderer.renderRegion(file, look, grain, adjustments, region)
            assertEquals(what, region.width to region.height, part.width to part.height)
            assertArrayEquals("$what, $region", whole.pixels(region), part.pixels())
        }
    }

    /** 240 x 144 as stored, which takes three bands. */
    private fun chart(orientation: Int, neutral: DoubleArray = ChartDng.DAYLIGHT) =
        ChartDng.encode(orientation, across = 3, down = 3, neutral = neutral)

    /** As long as a whole frame, or each pixel would hold more crystals, but narrow to be quick. */
    private fun sliver(orientation: Int, neutral: DoubleArray = ChartDng.DAYLIGHT) =
        ChartDng.encode(orientation, across = 51, neutral = neutral) {
            put(Tag.DEFAULT_CROP_SIZE, longs(ChartDng.CROP_WIDTH * 51, SLIVER))
        }

    private fun write(dng: ByteArray): File = folder.newFile().apply { writeBytes(dng) }

    private fun Bitmap.pixels(region: Region = Region(0, 0, width, height)): IntArray =
        IntArray(region.width * region.height).also {
            getPixels(it, 0, region.width, region.left, region.top, region.width, region.height)
        }

    private companion object {
        val ADJUSTED = Adjustments(stops = 1f, kelvin = 4000, glow = 2f, lift = 0.5f)

        /** The short side of a sliver in pixels. */
        const val SLIVER = 12
    }
}
