package com.camapp.probe.render

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import java.io.File
import java.util.concurrent.CancellationException
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    private val blackAndWhite = listOf(Look.Silver, Look.BlackSun, Look.Ortho)
    private val forTheDay = films.filter { checkNotNull(it.kelvin) >= 5000 } - blackAndWhite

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

    /** Different looks could still be the wrong ones, if the engine mixed up their ids. */
    @Test fun developsTheLookThatWasAskedFor() {
        val file = write(chart(orientation = 1))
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

    /**
     * Most looks for the day share a balance, so only their colours, tones and grain can tell whether the
     * engine mixed up their ids. Together with the tests of black and white, it lets no two trade places.
     * These are the looks up to Two-Strip. Some of the later ones go further, and are up next.
     */
    @Test fun givesEveryLookForTheDayItsOwnCharacter() {
        val file = write(chart(orientation = 1))
        val sliver = write(sliver())
        val looks = forTheDay.filter { it.id <= Look.TwoStrip.id }
        fun assertMost(what: String, look: Look, measure: (Look) -> Int) = assertMost(what, look, looks, measure)

        val greys = looks.associateWith { greyPatch(file, it) }
        assertMost("warmth in grey", Look.Ochre) { warmth(greys.getValue(it)) }
        val highlights = looks.associateWith { greyPatch(file, it, Adjustments(stops = 2f)) }
        assertMost("warmth in its highlights", Look.Afternoon) { warmth(highlights.getValue(it)) }

        val shadows = looks.associateWith { greyPatch(file, it, Adjustments(stops = -3f)) }
        assertMost("light in its shadows", Look.Instant) { brightness(shadows.getValue(it)) }
        assertMost("cyan in its shadows", Look.Lagoon) {
            val shadow = shadows.getValue(it)
            minOf(Color.green(shadow), Color.blue(shadow)) - Color.red(shadow)
        }

        val reds = looks.associateWith { redPatch(file, it) }
        assertMost("colour", Look.ThreeStrip) { colour(reds.getValue(it)) }
        val muted = listOf(Look.BleachBypass, Look.Portrait, Look.Daylight)
        assertRises("Colour of $muted", muted.map { colour(reds.getValue(it)) })
        // Instant is about as muted, but pale where silver leaves deep blacks.
        val dense = listOf(Look.BleachBypass, Look.Overcast, Look.Daylight)
        assertRises("Shadows of $dense", dense.map { brightness(shadows.getValue(it)) })

        val greens = looks.associateWith { greenPatch(file, it) }
        assertMost("cyan in green", Look.TwoStrip) {
            val green = greens.getValue(it)
            minOf(Color.green(green), Color.blue(green)) - Color.red(green)
        }
        // Portrait has about as much of it as Overcast, but not its shadows.
        val soft = listOf(Look.Super16, Look.Matinee, Look.Overcast, Look.Daylight)
        assertRises("Colour of green in $soft", soft.map { colour(greens.getValue(it)) })

        val grain = looks.associateWith { roughness(NeutralRenderer.render(sliver, it, grain = true)) }
        assertMost("grain", Look.Super16) { grain.getValue(it) }
    }

    /** What each of the looks after Two-Strip has more of than any other for the day, those before it included. */
    @Test fun givesEveryLaterLookForTheDayItsOwnCharacter() {
        val file = write(chart(orientation = 1))
        fun assertMost(what: String, look: Look, measure: (Look) -> Int) = assertMost(what, look, forTheDay, measure)
        fun greys(stops: Float) = forTheDay.associateWith { greyPatch(file, it, Adjustments(stops = stops)) }
        val (deepest, shadows, greys) = listOf(-3f, -2f, 0f).map(::greys)
        val highlights = greys(2f)
        val reds = forTheDay.associateWith { redPatch(file, it) }
        fun assertAtLeast(what: String, least: Int, value: Int) = assertTrue("$what is $value", value >= least)

        assertMost("cyan in its shadows", Look.CrossProcess) {
            val shadow = shadows.getValue(it)
            minOf(Color.green(shadow), Color.blue(shadow)) - Color.red(shadow)
        }
        val yellow = highlights.getValue(Look.CrossProcess)
        assertAtLeast("Yellow in Cross Process", 50, minOf(Color.red(yellow), Color.green(yellow)) - Color.blue(yellow))

        assertMost("black in its shadows", Look.Chrome) { -brightness(shadows.getValue(it)) }
        assertMost("colour", Look.Chrome) { colour(reds.getValue(it)) }

        assertMost("warmth in grey", Look.Redscale) { warmth(greys.getValue(it)) }
        assertAtLeast("The warmth of blue on Redscale", 80, warmth(bluePatch(file, Look.Redscale)))

        assertMost("light in grey", Look.Pastel) { brightness(greys.getValue(it)) }
        val pale = listOf(Look.Pastel, Look.Daylight)
        assertRises("Colour of green in $pale", pale.map { colour(greenPatch(file, it)) })

        assertMost("green in its shadows", Look.Velvet) {
            val shadow = deepest.getValue(it)
            Color.green(shadow) - maxOf(Color.red(shadow), Color.blue(shadow))
        }
        val amber = listOf(Look.Ochre, Look.Afternoon, Look.Velvet)
        assertRises("Warm highlights of $amber", amber.map { warmth(highlights.getValue(it)) })
        val rich = listOf(Look.Daylight, Look.Velvet)
        assertRises("Colour of red in $rich", rich.map { colour(reds.getValue(it)) })

        assertMost("plum in its shadows", Look.Expired) {
            val shadow = deepest.getValue(it)
            minOf(Color.red(shadow), Color.blue(shadow)) - Color.green(shadow)
        }
        val faded = listOf(Look.Daylight, Look.Expired)
        assertRises("Shadows of $faded", faded.map { brightness(deepest.getValue(it)) })
    }

    /** Its crystals have grown with age, and a body with a smaller frame shows them larger still. */
    @Test fun growsTheGrainOfExpiredWithTheBody() {
        val sliver = write(sliver())
        fun develop(body: FilmBody?) =
            NeutralRenderer.render(sliver, Look.Expired, grain = true, kit = body?.let { CameraKit(it) })
        val bodies = listOf(FilmBody.FullFrame, FilmBody.HalfFrame, FilmBody.Super16)
        assertRises("Grain on $bodies", bodies.map { roughness(develop(it)) })
        assertTrue("35 mm is what it comes on", develop(FilmBody.FullFrame).sameAs(develop(null)))

        // Next to a film with crystals of the usual size, on the same body. The two print blue about as bright.
        // In red and grey, the harder print of Daylight shows its grain almost as much.
        val whole = write(ChartDng.encode(orientation = 1, across = LONG))
        val blue = Region(
            left = ChartDng.CROP_WIDTH * LONG / 8,
            top = ChartDng.CROP_HEIGHT * 3 / 4,
            width = ChartDng.CROP_WIDTH * LONG / 4,
            height = 4,
        )
        val (usual, grown) = listOf(Look.Daylight, Look.Expired).map {
            val kit = CameraKit(FilmBody.FullFrame)
            deviation(NeutralRenderer.renderRegion(whole, it, grain = true, region = blue, kit = kit).pixels())
        }
        // It is 1.15 times as rough, and would only be 0.83 times with crystals of the same size.
        assertTrue("Grain of $grown after $usual on Daylight", grown > usual * 1.05)
    }

    /** Only the greys that red and blue turn into can tell these films apart. */
    @Test fun givesEveryBlackAndWhiteFilmItsOwnGreysForRedAndBlue() {
        val file = write(chart(orientation = 1))
        // The orange filter of Black Sun holds back blue, and Ortho takes in the most of it.
        val byBlue = listOf(Look.BlackSun, Look.Silver, Look.Ortho)
        assertRises("Blue on $byBlue", byBlue.map { brightness(bluePatch(file, it)) })
        val byRed = listOf(Look.Ortho, Look.Silver)
        assertRises("Red on $byRed", byRed.map { brightness(redPatch(file, it)) })

        // Both patches are equally strong, so only the film can set them this far apart.
        val (red, blue) = listOf(redPatch(file, Look.Ortho), bluePatch(file, Look.Ortho))
        assertTrue("${describe(red)} and ${describe(blue)}", brightness(blue) >= brightness(red) + 60)
    }

    /** Not even light of another colour may tint it, nor crystals, which every layer has of its own. */
    @Test fun leavesColourOutOfBlackAndWhiteFilmOnly() {
        val file = write(chart(orientation = 1))
        val sliver = write(sliver())
        for (look in blackAndWhite) {
            val balances = listOf(2000, 5500, 7500).map { Adjustments(kelvin = it) } + AS_SHOT
            for (adjustments in balances + Adjustments() + ADJUSTED) {
                assertGrey("$look with $adjustments", NeutralRenderer.render(file, look, adjustments = adjustments))
            }
            assertGrey("$look with grain", NeutralRenderer.render(sliver, look, grain = true))
        }
        for (look in films - blackAndWhite) {
            assertFalse("$look has no colour", NeutralRenderer.render(file, look).pixels().all(::isGrey))
        }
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
     * limits how pure bright light can be, which would hide some of that. Redscale has next to nothing but red
     * down there and barely shows it in a grey card, so it is exposed more.
     */
    @Test fun balancesTheFilmForTheLightAskedFor() {
        val file = write(chart(orientation = 1))
        fun warmths(look: Look, stops: Float, vararg kelvin: Int) =
            kelvin.map { warmth(greyPatch(file, look, Adjustments(stops = stops, kelvin = it))) }
        for (look in films - blackAndWhite - Look.Redscale) {
            assertRises("$look by kelvin", warmths(look, stops = -2f, 3200, 4500, 7500))
        }
        assertRises("Redscale by kelvin", warmths(Look.Redscale, stops = 1f, 3200, 4500, 7500))
    }

    /**
     * The same chart in daylight and in greenish light. Only the white balance that the camera noted for each
     * makes grey look alike in both, as no colour temperature takes out a tint.
     */
    @Test fun balancesTheFilmAsShotIncludingTheTint() {
        val daylight = write(chart(orientation = 1))
        val greenish = write(
            ChartDng.encode(orientation = 1, across = LARGER, down = LARGER, neutral = ChartDng.GREENISH),
        )
        for (look in listOf(Look.Tungsten, Look.Daylight)) {
            val expected = greyPatch(daylight, look, AS_SHOT)
            fun strays(adjustments: Adjustments): Int {
                val grey = greyPatch(greenish, look, adjustments)
                return maxOf(
                    abs(redCast(grey) - redCast(expected)),
                    abs(blueCast(grey) - blueCast(expected)),
                )
            }
            val asShot = strays(AS_SHOT)
            assertTrue("$look as shot is $asShot off", asShot <= 6)
            val others = listOf(2000, 3200, 4500, 5500, 7500).map { Adjustments(kelvin = it) } + Adjustments()
            for (other in others) {
                val off = strays(other)
                assertTrue("$look with $other is only $off off", off >= 15)
            }
        }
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

    /**
     * Black film shows nothing of the lamp but its glow. A whole night takes a while on every film, so
     * all but one develop only the pixel that counts. A faint glow drowns in the black of Chrome, as on any
     * slide, so its lamp has to be brighter.
     */
    @Test fun glowsAroundLampsAsStronglyAsAskedFor() {
        val file = write(ChartDng.encodeLamp(LAMP, across = NIGHT, down = NIGHT))
        val beside = Region(
            left = ChartDng.CROP_WIDTH * NIGHT / 2 + LAMP,
            top = ChartDng.CROP_HEIGHT * NIGHT / 2,
            width = 1,
            height = 1,
        )
        fun glowing(look: Look, glow: Float): Int {
            val adjustments = Adjustments(stops = if (look == Look.Chrome) 3f else 0f, glow = glow)
            return NeutralRenderer.renderRegion(file, look, adjustments = adjustments, region = beside).getPixel(0, 0)
        }
        for (look in films) assertRises("$look by glow", listOf(0f, 1f, 2f).map { brightness(glowing(look, it)) })

        val whole = NeutralRenderer.render(file, Look.NightCity, adjustments = Adjustments(glow = 2f))
        assertEquals(whole.getPixel(beside.left, beside.top), glowing(Look.NightCity, 2f))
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
        for (adjusted in listOf(Adjustments(stops = 2f, kelvin = 7500, glow = 2f, lift = 2f), AS_SHOT)) {
            assertTrue(neutral.sameAs(NeutralRenderer.render(file, Look.Neutral, adjustments = adjusted)))
        }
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
        // checks after each block of crystals that the calling thread develops. That gets far more than
        // two of the 192, though how many depends on the other threads.
        for (last in listOf(1, SEED_CHECKS, beforeCrystals + 1, beforeCrystals + 3)) {
            assertGivesUp(file, grain = true, last)
            assertGivesUp(file, grain = true, last, Look.NightCity, ADJUSTED)
        }
    }

    @Test fun growsTheSameCrystalsFromTheSameFile() {
        val sliver = sliver()
        // The last sample lies far outside the crop, so this is another file of the same picture.
        val copy = sliver.copyOf().also { it[it.size - 2]++ }
        val smooth = render(sliver, Look.Tungsten)
        assertTrue("The files differ without grain", smooth.sameAs(render(copy, Look.Tungsten)))

        val grainy = render(sliver, Look.Tungsten, grain = true)
        assertFalse("There is no grain", grainy.sameAs(smooth))
        assertTrue("The grain changed", grainy.sameAs(render(sliver, Look.Tungsten, grain = true)))
        assertFalse("Both files have one grain", grainy.sameAs(render(copy, Look.Tungsten, grain = true)))
    }

    @Test fun aFileThatIsWrittenAgainGrowsOtherCrystals() {
        val first = sliver()
        val second = first.copyOf().also { it[it.size - 2]++ } // Another file of the same size and picture.
        val file = write(first)
        SystemClock.sleep(SETTLED_MILLIS) // From now on, its seed is kept.
        val grainy = NeutralRenderer.render(file, Look.Tungsten, grain = true)
        assertTrue("The grain changed", grainy.sameAs(NeutralRenderer.render(file, Look.Tungsten, grain = true)))

        file.writeBytes(second)
        val rewritten = NeutralRenderer.render(file, Look.Tungsten, grain = true)
        assertFalse("The grain is of the old file", rewritten.sameAs(grainy))
        assertTrue("The grain isn't of the new file", rewritten.sameAs(render(second, Look.Tungsten, grain = true)))
    }

    @Test fun developsTheSamePixelsOnAnyNumberOfThreads() {
        val chart = write(chart(orientation = 6))
        val sliver = write(sliver())
        for ((file, look, grain) in listOf(
            Triple(chart, Look.NightCity, false),
            Triple(sliver, Look.Tungsten, true),
            Triple(sliver, Look.Super16, true),
        )) {
            val expected = NeutralRenderer.render(file, look, grain, ADJUSTED, backend = GrainBackend.Processor)
            for (threads in listOf(1, 3, 5)) {
                // The GPU would develop the crystals without them.
                val scan = NeutralRenderer.render(file, look, grain, ADJUSTED, threads, backend = GrainBackend.Processor)
                assertTrue("$look on $threads threads, grain: $grain", scan.sameAs(expected))
            }
        }
    }

    /** Bands are cut from the sensor's rows, which are columns of a scan that was turned upright. */
    @Test fun reportsEveryBandOfFilm() {
        for (orientation in listOf(1, 6)) {
            val file = write(chart(orientation))
            assertReports("smooth in orientation $orientation", bands = 3) {
                NeutralRenderer.render(file, Look.Tungsten, onProgress = it)
            }
        }

        // Narrow strips of a photo as long as a real one, across 130 of its rows, so the crystals are quick.
        for ((orientation, region) in listOf(1 to Region(2000, 10, 16, 130), 6 to Region(10, 2000, 130, 16))) {
            val file = write(ChartDng.encode(orientation, across = LONG, down = LARGER))
            assertReports("grain in orientation $orientation", bands = 3) {
                // The GPU has smaller bands.
                NeutralRenderer.renderRegion(
                    file, Look.Tungsten, grain = true, region = region, backend = GrainBackend.Processor, onProgress = it,
                )
            }
        }
    }

    private fun assertReports(what: String, bands: Int, render: ((Int, Int) -> Unit) -> Unit) {
        val reports = mutableListOf<Pair<Int, Int>>()
        render { done, total -> reports += done to total }
        assertEquals(what, (1..bands).map { it to bands }, reports)
    }

    /** Large enough to take three bands. */
    private fun chart(orientation: Int) = ChartDng.encode(orientation, across = LARGER, down = LARGER)

    /** As long as a whole frame, but only four pixels high so that its crystals are quick. */
    private fun sliver() = ChartDng.encode(orientation = 1, across = LONG) {
        put(Tag.DEFAULT_CROP_SIZE, longs(ChartDng.CROP_WIDTH * LONG, 4))
    }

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
            // GpuGrainTest gives up on the GPU.
            NeutralRenderer.render(file, look, grain, adjustments, backend = GrainBackend.Processor) {
                if (++checks == last) throw reason
            }
        }
        assertSame(reason, thrown)
        assertEquals(last, checks)
    }

    private fun assertMost(what: String, look: Look, looks: List<Look>, measure: (Look) -> Int) =
        assertRises("$look has the most $what", listOf((looks - look).maxOf(measure), measure(look)))

    /** By more than rounding could explain. */
    private fun assertRises(what: String, values: List<Int>) =
        assertTrue("$what: $values", values.zipWithNext().all { (value, next) -> next >= value + 3 })

    /** In more than one tone, as a scan that is all black would have no colour either. */
    private fun assertGrey(what: String, scan: Bitmap) {
        val tones = scan.pixels().distinct()
        val tinted = tones.find { !isGrey(it) }
        assertNull("$what has ${tinted?.let(::describe)}", tinted)
        assertTrue("$what is blank", tones.size > 1)
    }

    private fun isGrey(pixel: Int) =
        Color.red(pixel) == Color.green(pixel) && Color.green(pixel) == Color.blue(pixel)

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

    private fun redPatch(file: File, look: Look): Int {
        val scan = NeutralRenderer.render(file, look)
        return scan.getPixel(scan.width / 4, scan.height / 4)
    }

    private fun greenPatch(file: File, look: Look): Int {
        val scan = NeutralRenderer.render(file, look)
        return scan.getPixel(scan.width * 3 / 4, scan.height / 4)
    }

    private fun bluePatch(file: File, look: Look): Int {
        val scan = NeutralRenderer.render(file, look)
        return scan.getPixel(scan.width / 4, scan.height * 3 / 4)
    }

    /** How far the brightness of a [sliver] strays from its average, well inside the red patch. */
    private fun roughness(scan: Bitmap): Int {
        val patch = IntArray(scan.width / 4 * scan.height)
        scan.getPixels(patch, 0, scan.width / 4, scan.width / 8, 0, scan.width / 4, scan.height)
        return deviation(patch).roundToInt()
    }

    /** How far the brightness of [pixels] strays from its average. */
    private fun deviation(pixels: IntArray): Double {
        val tones = pixels.map(::brightness)
        val average = tones.average()
        return sqrt(tones.map { (it - average) * (it - average) }.average())
    }

    private fun brightness(pixel: Int) = Color.red(pixel) + Color.green(pixel) + Color.blue(pixel)

    private fun warmth(pixel: Int) = Color.red(pixel) - Color.blue(pixel)

    private fun redCast(pixel: Int) = Color.red(pixel) - Color.green(pixel)

    private fun blueCast(pixel: Int) = Color.blue(pixel) - Color.green(pixel)

    /** How far a pixel is from grey. */
    private fun colour(pixel: Int): Int {
        val (red, green, blue) = listOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
        return maxOf(red, green, blue) - minOf(red, green, blue)
    }

    private fun describe(pixel: Int) = "rgb(${Color.red(pixel)}, ${Color.green(pixel)}, ${Color.blue(pixel)})"

    private companion object {
        val ADJUSTED = Adjustments(stops = 1f, kelvin = 4000, glow = 2f, lift = 1f)

        val AS_SHOT = Adjustments(kelvin = Adjustments.AS_SHOT_BALANCE)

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
