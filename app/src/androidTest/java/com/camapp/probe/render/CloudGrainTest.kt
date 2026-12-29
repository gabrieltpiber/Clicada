package com.camapp.probe.render

import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import java.io.File
import java.util.concurrent.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Compares clouds from every GPU backend that passes its trial with those from the processor. The app never uses the
 * others, and an emulator may have none. The log has what each one is worth, under ClicadaClouds.
 */
class CloudGrainTest {
    @get:Rule val folder = TemporaryFolder()

    @Before fun findsTheBackends() {
        // The Galaxy S23 is the phone that this was made for.
        if (Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL == "SM8550") assertEquals("Some can't be used", 2, gpus.size)
    }

    /** A GPU that fails in a photo goes unnoticed otherwise, as nobody can use it any more. */
    @After fun theBackendsStillWork() {
        for (backend in gpus) assertTrue("$backend failed", NeutralRenderer.cloudsOn(backend.ordinal))
    }

    @Test fun theProcessorPassesItsTrial() = assertTrue(paces.getValue(GrainBackend.Processor) > 0)

    @Test fun developsTheSamePixelsInEveryLook() {
        val file = photo()
        for (look in Look.entries.filter { it.film }) assertSamePixels(file, look, Region(1950, 60, 150, 140))
    }

    @Test fun developsTheSamePixelsInEveryFormatAndAtTheEdges() {
        // High enough for the square format, and still within what the engine takes. Down has to be odd.
        val file = photo(down = 41)
        val aspects = listOf(Aspect.Wide, Aspect.FourFive, Aspect.Full, Aspect.Square)
        for ((body, aspect) in FilmBody.entries zip aspects) {
            // Its corners are darker, so light that is mirrored wrongly past an edge shows.
            val kit = CameraKit(body, Optic.PlasticGlass, aspect = aspect)
            val smooth = NeutralRenderer.render(file, Look.Daylight, kit = kit)
            val (width, height) = smooth.width to smooth.height
            smooth.recycle()
            assertTrue("$body is only $width x $height", maxOf(width, height) >= NeutralRenderer.MIN_GRAIN_SIDE)
            for (part in listOf(Region(0, 0, 70, 40), Region(width - 70, height - 40, 70, 40))) {
                assertSamePixels(file, Look.Daylight, part, kit)
                // A larger region is cut into other bands and tiles.
                val around = Region(minOf(part.left, width - 200), minOf(part.top, height - 170), 200, 170)
                val large = render(file, Look.Daylight, around, GrainBackend.Processor, kit)
                val (left, top) = part.left - around.left to part.top - around.top
                val cut = Bitmap.createBitmap(large, left, top, part.width, part.height)
                assertTrue("$body differs in $part", cut.sameAs(render(file, Look.Daylight, part, GrainBackend.Processor, kit)))
            }
        }
    }

    /** Expired on Super 16, whose clouds reach the furthest. */
    @Test fun developsTheSamePixelsWithTheCoarsestGrain() {
        val file = photo()
        val kit = CameraKit(FilmBody.Super16)
        val region = Region(1950, 60, 150, 140)
        assertSamePixels(file, Look.Expired, region, kit)
        val usual = render(file, Look.Expired, region, GrainBackend.Processor)
        assertFalse("The body is lost", usual.sameAs(render(file, Look.Expired, region, GrainBackend.Processor, kit)))
    }

    @Test fun differsFromCrystalsAndFromNoGrain() {
        val file = photo()
        val region = Region(1000, 60, 100, 100)
        val clouds = render(file, Look.Daylight, region, GrainBackend.Processor)
        assertFalse(clouds.sameAs(NeutralRenderer.renderRegion(file, Look.Daylight, grain = true, region = region)))
        assertFalse(clouds.sameAs(NeutralRenderer.renderRegion(file, Look.Daylight, region = region)))
    }

    @Test fun stopsWhenTheCallerGivesUpAndCarriesOnAfterwards() {
        val file = photo()
        val region = Region(1000, 0, 300, 200)
        for (backend in listOf(GrainBackend.Processor) + gpus) for (last in listOf(1, 2, 5, 12)) {
            val reason = CancellationException()
            var count = 0
            val thrown = assertThrows("$backend at $last", CancellationException::class.java) {
                render(file, Look.Super16, region, backend) { if (++count == last) throw reason }
            }
            assertSame(reason, thrown)
            assertEquals("It went on", last, count)
        }
        assertSamePixels(file, Look.Super16, region)
    }

    /** Nobody who asks for a backend may get another one. */
    @Test fun refusesABackendThatIsBusy() {
        val file = photo()
        val region = Region(1000, 0, 100, 200)
        for (backend in gpus) {
            var refused = 0
            NeutralRenderer.renderRegion(
                file, Look.Super16, grain = true, region = region, backend = backend, texture = GrainTexture.Clouds,
                onProgress = { _, _ ->
                    assertThrows(IllegalStateException::class.java) { render(file, Look.Super16, region, backend) }
                    refused++
                },
            )
            assertTrue("$backend was never busy", refused > 0)
        }
        assertThrows(IllegalStateException::class.java) {
            NeutralRenderer.renderRegion(file, Look.Super16, grain = true, region = region, backend = GrainBackend.Gles)
        }
    }

    @Test fun choosesABackendByItself() {
        val file = photo()
        val region = Region(1000, 0, 100, 200)
        var chosen: GrainBackend? = null
        val scan = NeutralRenderer.renderRegion(
            file, Look.Super16, grain = true, region = region, texture = GrainTexture.Clouds, onDeveloped = { chosen = it },
        )
        Log.i("ClicadaClouds", "$chosen was chosen")
        assertTrue("$chosen", chosen == GrainBackend.Processor || chosen in gpus)
        assertTrue(scan.sameAs(render(file, Look.Super16, region, GrainBackend.Processor)))
    }

    private fun assertSamePixels(file: File, look: Look, region: Region, kit: CameraKit? = null) {
        val expected = render(file, look, region, GrainBackend.Processor, kit)
        for (backend in gpus) {
            assertTrue("$look differs on $backend in $region, $kit", render(file, look, region, backend, kit).sameAs(expected))
        }
    }

    private fun render(
        file: File,
        look: Look,
        region: Region,
        backend: GrainBackend,
        kit: CameraKit? = null,
        checkActive: () -> Unit = {},
    ): Bitmap {
        var developedOn: GrainBackend? = null
        val scan = NeutralRenderer.renderRegion(
            file, look, grain = true, region = region, backend = backend, kit = kit, texture = GrainTexture.Clouds,
            onDeveloped = { developedOn = it }, checkActive = checkActive,
        )
        assertEquals(backend, developedOn)
        return scan
    }

    /** As long as a whole frame, or it would be a finer film. */
    private fun photo(down: Int = 11): File =
        folder.newFile().apply { writeBytes(ChartDng.encode(orientation = 1, across = 51, down = down)) }

    private companion object {
        /** Each backend is only tried once for all tests. */
        val paces: Map<GrainBackend, Long> by lazy {
            GrainBackend.entries.associateWith { backend ->
                NeutralRenderer.probeClouds(backend.ordinal, NeutralRenderer.DEFAULT_THREADS) {}
                    .also { Log.i("ClicadaClouds", "$backend takes $it us for a megapixel") }
            }
        }

        val gpus: List<GrainBackend> by lazy {
            paces.filter { (backend, pace) -> backend != GrainBackend.Processor && pace > 0 }.keys.toList()
        }
    }
}
