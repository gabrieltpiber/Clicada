package com.camapp.probe.render

import android.graphics.Bitmap
import android.graphics.Color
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

/** Takes negatives from disk to film through the real engine. Its own tests cover what it makes of them. */
class LookRenderTest {
    @get:Rule val folder = TemporaryFolder()

    private val films = Look.entries - Look.Neutral

    /** Film is developed the way the sensor lay, so turning the phone moves pixels and changes none. */
    @Test fun standsEveryFilmUpright() {
        for (look in films) {
            val level = render(chart(orientation = 1), look)
            val width = level.width
            val height = level.height
            assertSize(ChartDng.CROP_WIDTH * LARGER, ChartDng.CROP_HEIGHT * LARGER, level)
            val pixels = level.pixels()

            val clockwise = render(chart(orientation = 6), look)
            assertSize(height, width, clockwise)
            assertArrayEquals(
                "$look, a quarter turn clockwise",
                turned(height, width) { x, y -> pixels[(height - 1 - x) * width + y] },
                clockwise.pixels(),
            )
            val anticlockwise = render(chart(orientation = 8), look)
            assertSize(height, width, anticlockwise)
            assertArrayEquals(
                "$look, a quarter turn anticlockwise",
                turned(height, width) { x, y -> pixels[x * width + width - 1 - y] },
                anticlockwise.pixels(),
            )
        }
    }

    /** Nothing above would notice if all of them were upside down. */
    @Test fun putsThePatchesOfTheChartInTheirPlaces() {
        val bitmap = render(chart(orientation = 1), Look.Tungsten)
        val green = bitmap.getPixel(bitmap.width * 3 / 4, bitmap.height / 4)
        val blue = bitmap.getPixel(bitmap.width / 4, bitmap.height * 3 / 4)

        assertTrue(describe(green), Color.green(green) > maxOf(Color.red(green), Color.blue(green)))
        assertTrue(describe(blue), Color.blue(blue) > maxOf(Color.red(blue), Color.green(blue)))
    }

    /** engine/android/src/film.rs has the same numbers. The order of the looks must not decide them. */
    @Test fun keepsTheIdsThatTheEngineKnows() {
        assertEquals(
            mapOf(
                Look.Neutral to 0,
                Look.Tungsten to 1,
                Look.Midnight to 2,
                Look.Silver to 3,
                Look.NightCity to 4,
                Look.Daylight to 5,
            ),
            Look.entries.associateWith { it.id },
        )
    }

    /** Different looks could still be the wrong ones, if the engine mixed up their ids. */
    @Test fun developsTheLookThatWasAskedFor() {
        val file = write(chart(orientation = 1))
        for (pixel in NeutralRenderer.render(file, Look.Silver).pixels()) {
            val grey = Color.red(pixel) == Color.green(pixel) && Color.green(pixel) == Color.blue(pixel)
            assertTrue("Silver has ${describe(pixel)}", grey)
        }

        val midnight = NeutralRenderer.render(file, Look.Midnight)
        val red = midnight.getPixel(midnight.width / 4, midnight.height / 4)
        val blue = midnight.getPixel(midnight.width / 4, midnight.height * 3 / 4)
        // Compared with each other, as a cool cast over grey would tint both patches alike.
        assertTrue("${describe(red)} and ${describe(blue)}", warmth(red) - warmth(blue) >= 40)

        // Tungsten keeps its colour too, but isn't as cool.
        val tungsten = NeutralRenderer.render(file, Look.Tungsten)
        val warmer = tungsten.getPixel(tungsten.width / 4, tungsten.height / 4)
        assertTrue("${describe(red)} and ${describe(warmer)}", warmth(red) < warmth(warmer))

        // Daylight film sees the same light as warmer still.
        val (daylightGrey, tungstenGrey) = listOf(Look.Daylight, Look.Tungsten).map { greyPatch(file, it) }
        val greys = "${describe(daylightGrey)} and ${describe(tungstenGrey)}"
        assertTrue(greys, warmth(daylightGrey) >= warmth(tungstenGrey) + 10)
    }

    @Test fun developsEveryLookDifferently() {
        val file = write(chart(orientation = 1))
        val scans = Look.entries.map { it to NeutralRenderer.render(file, it) }
        for ((look, scan) in scans) for ((other, otherScan) in scans) {
            assertEquals("$look looks like $other", look == other, scan.sameAs(otherScan))
        }
    }

    @Test fun exposesByTheStopsAskedFor() {
        val file = write(chart(orientation = 1))
        for (look in films) assertRises("$look by stops", listOf(-3f, -1f, 0f, 1f).map {
            brightness(greyPatch(file, look, Adjustments(stops = it)))
        })
    }

    /**
     * The higher the balance of a film, the warmer the same light looks on it. Exposed less, as film
     * limits how pure bright light can be, which would hide some of that.
     */
    @Test fun balancesTheFilmForTheLightAskedFor() {
        val file = write(chart(orientation = 1))
        for (look in films - Look.Silver) assertRises("$look by kelvin", listOf(3200, 4500, 7500).map {
            warmth(greyPatch(file, look, Adjustments(stops = -2f, kelvin = it)))
        })
    }

    /** The engine has the balance of every film too. The app shows its own number, so they have to agree. */
    @Test fun balancesEveryFilmForTheLightThatTheAppShows() {
        val file = write(chart(orientation = 1))
        for (look in films) {
            val kelvin = checkNotNull(look.kelvin)
            val balanced = NeutralRenderer.render(file, look, adjustments = Adjustments(kelvin = kelvin))
            assertTrue("$look isn't balanced for $kelvin K", balanced.sameAs(NeutralRenderer.render(file, look)))
        }
    }

    /** Black film shows nothing of the lamp but its glow. */
    @Test fun glowsAroundLampsAsStronglyAsAskedFor() {
        val file = write(ChartDng.encodeLamp(LAMP, across = NIGHT, down = NIGHT))
        for (look in films) assertRises("$look by glow", listOf(0f, 1f, 2f).map {
            val scan = NeutralRenderer.render(file, look, adjustments = Adjustments(glow = it))
            brightness(scan.getPixel(scan.width / 2 + LAMP, scan.height / 2))
        })
    }

    @Test fun brightensTheScanAsFarAsAskedFor() {
        val file = write(chart(orientation = 1))
        for (look in films) assertRises("$look by lift", listOf(-2f, 0f, 2f).map {
            brightness(greyPatch(file, look, Adjustments(stops = -2f, lift = it)))
        })
    }

    /** The engine has ranges of its own, and refuses what lies outside them. */
    @Test fun developsAtTheEndsOfEveryRange() {
        val file = write(ChartDng.encode(orientation = 1))
        for (look in films) {
            for (ends in listOf(Adjustments(-3f, 2000, 0f, -2f), Adjustments(3f, 7500, 2f, 2f))) {
                NeutralRenderer.render(file, look, adjustments = ends)
            }
        }
    }

    @Test fun keepsTheNeutralScanAsItWas() {
        val file = write(chart(orientation = 6))
        val neutral = NeutralRenderer.render(file)

        assertTrue(neutral.sameAs(NeutralRenderer.render(file, Look.Neutral)))
        // It has no crystals to show, and doesn't mind that the chart is too small for them.
        assertTrue(neutral.sameAs(NeutralRenderer.render(file, Look.Neutral, grain = true)))
        val adjusted = Adjustments(stops = 2f, kelvin = 7500, glow = 2f, lift = 2f)
        assertTrue(neutral.sameAs(NeutralRenderer.render(file, Look.Neutral, adjustments = adjusted)))
    }

    /** The neutral scan does without this matrix, so the file can be imported. */
    @Test fun refusesFilmWithoutTheColourMatrixItNeeds() {
        val file = write(ChartDng.encode(orientation = 1) { remove(Tag.COLOR_MATRIX_1) })
        NeutralRenderer.check(file)
        NeutralRenderer.render(file)

        for (look in films) {
            assertRefused("The DNG has no usable ColorMatrix1, which film depends on.") {
                NeutralRenderer.render(file, look)
            }
        }
    }

    /** At once, as reading a whole file for its seed takes a while. The first check comes before that. */
    @Test fun refusesGrainInATinyPhotoBeforeLookingForItsSeed() {
        val file = write(ChartDng.encode(orientation = 1))
        for (look in films) {
            NeutralRenderer.render(file, look)
            var checks = 0
            assertRefused("The photo is 80x48. Film grain needs 1000 pixels on the long side.") {
                NeutralRenderer.render(file, look, grain = true, ADJUSTED) { checks++ }
            }
            assertEquals("$look had begun", 0, checks)
        }
    }

    @Test fun stopsFilmWhereverTheCallerGivesUp() {
        val file = write(chart(orientation = 1))
        val checks = countChecks(file)
        assertTrue("$checks checks", checks > ChartDng.CROP_HEIGHT * LARGER)

        for (last in listOf(1, 2, checks / 2, checks)) {
            assertGivesUp(file, grain = false, last)
            assertGivesUp(file, grain = false, last, Look.NightCity, ADJUSTED)
        }
    }

    /** The crystals of a whole frame can take minutes, and nobody should have to sit them out. */
    @Test fun stopsAmongTheCrystalsWhenTheCallerGivesUp() {
        val file = write(ChartDng.encode(orientation = 1, across = LONG))
        // A single band. The engine checks as often as this before it gets to the crystals.
        val beforeCrystals = SEED_CHECKS + countChecks(file)

        // While the file is read for the seed, before the first crystal, and after some. The engine
        // checks before each of the three layers, so it always gets that far.
        for (last in listOf(1, SEED_CHECKS, beforeCrystals + 1, beforeCrystals + 3)) {
            assertGivesUp(file, grain = true, last)
            assertGivesUp(file, grain = true, last, Look.NightCity, ADJUSTED)
        }
    }

    /** On a sliver of film, as long as a whole frame but only four pixels high to be quick. */
    @Test fun growsTheSameCrystalsFromTheSameFile() {
        val sliver = ChartDng.encode(orientation = 1, across = LONG) {
            put(Tag.DEFAULT_CROP_SIZE, longs(ChartDng.CROP_WIDTH * LONG, 4))
        }
        // The last sample lies far outside the crop, so this is another file of the same picture.
        val copy = sliver.copyOf().also { it[it.size - 2]++ }
        val smooth = render(sliver, Look.Tungsten)
        assertTrue("The files differ without grain", smooth.sameAs(render(copy, Look.Tungsten)))

        val grainy = render(sliver, Look.Tungsten, grain = true)
        assertFalse("There is no grain", grainy.sameAs(smooth))
        assertTrue("The grain changed", grainy.sameAs(render(sliver, Look.Tungsten, grain = true)))
        assertFalse("Both files have one grain", grainy.sameAs(render(copy, Look.Tungsten, grain = true)))
    }

    /** Large enough to take three bands. */
    private fun chart(orientation: Int) = ChartDng.encode(orientation, across = LARGER, down = LARGER)

    private fun render(dng: ByteArray, look: Look, grain: Boolean = false): Bitmap =
        NeutralRenderer.render(write(dng), look, grain)

    private fun write(dng: ByteArray): File = folder.newFile().apply { writeBytes(dng) }

    /** How often film without grain checks that it is still wanted. */
    private fun countChecks(file: File): Int {
        var checks = 0
        NeutralRenderer.render(file, Look.Tungsten) { checks++ }
        return checks
    }

    /** Gives up at check number [last], which has to be the last one and to reach the caller as it is. */
    private fun assertGivesUp(
        file: File,
        grain: Boolean,
        last: Int,
        look: Look = Look.Tungsten,
        adjustments: Adjustments = Adjustments(),
    ) {
        val reason = CancellationException()
        var checks = 0
        val thrown = assertThrows("Went on after check $last", CancellationException::class.java) {
            NeutralRenderer.render(file, look, grain, adjustments) { if (++checks == last) throw reason }
        }
        assertSame(reason, thrown)
        assertEquals(last, checks)
    }

    /** By more than rounding could explain. */
    private fun assertRises(what: String, values: List<Int>) =
        assertTrue("$what: $values", values.zipWithNext().all { (value, next) -> next >= value + 3 })

    private fun assertRefused(reason: String, render: () -> Unit) {
        assertEquals(reason, assertThrows(reason, IllegalArgumentException::class.java) { render() }.message)
    }

    private fun assertSize(width: Int, height: Int, bitmap: Bitmap) =
        assertEquals("${width}x$height", "${bitmap.width}x${bitmap.height}")

    private fun Bitmap.pixels() = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }

    private fun turned(width: Int, height: Int, pixel: (x: Int, y: Int) -> Int) =
        IntArray(width * height) { pixel(it % width, it / width) }

    /** The middle of the grey patch of a level chart, on film. */
    private fun greyPatch(file: File, look: Look, adjustments: Adjustments = Adjustments()): Int {
        val scan = NeutralRenderer.render(file, look, adjustments = adjustments)
        return scan.getPixel(scan.width * 3 / 4, scan.height * 3 / 4)
    }

    private fun brightness(pixel: Int) = Color.red(pixel) + Color.green(pixel) + Color.blue(pixel)

    private fun warmth(pixel: Int) = Color.red(pixel) - Color.blue(pixel)

    private fun describe(pixel: Int) = "rgb(${Color.red(pixel)}, ${Color.green(pixel)}, ${Color.blue(pixel)})"

    private companion object {
        val ADJUSTED = Adjustments(stops = 1f, kelvin = 4000, glow = 2f, lift = 1f)

        /** Makes the chart 240 x 144. */
        const val LARGER = 3

        /** Makes the chart 4080 pixels long, like a real photo. In a smaller one each pixel holds more crystals. */
        const val LONG = 51

        /** Makes a night 1200 pixels long. Each is 30 um of film, and a glow reaches from 8 to 33 of them. */
        const val NIGHT = 15

        /** The side of a lamp at night. That far from its middle, there is glow but no lamp. */
        const val LAMP = 12

        /** The seed takes one for the only chunk of a chart, and one more to find the end of the file. */
        const val SEED_CHECKS = 2
    }
}
