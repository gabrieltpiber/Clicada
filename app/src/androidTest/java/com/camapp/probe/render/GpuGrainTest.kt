package com.camapp.probe.render

import android.graphics.Bitmap
import android.os.Build
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.Future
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
 * Compares crystals from the GPU with those from the processor. On a phone whose GPU the engine doesn't take, such as
 * the emulator, both come from the processor. That still has to work, but it says nothing about the GPU.
 */
class GpuGrainTest {
    @get:Rule val folder = TemporaryFolder()

    private var usable = false

    @Before fun opensTheGpu() {
        usable = NeutralRenderer.grainsOnGpu()
        // The Galaxy S23 is the phone that this was made for.
        if (Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL == "SM8550") assertTrue("The GPU isn't used", usable)
    }

    /** A GPU that fails goes unnoticed otherwise, as the processor starts over. */
    @After fun theGpuStillWorks() = assertEquals("The GPU failed", usable, NeutralRenderer.grainsOnGpu())

    @Test fun developsTheSamePixelsInEveryLook() {
        val file = photo(orientation = 1)
        for (look in Look.entries.filter { it.film }) assertSamePixels(file, look, Region(1950, 200, 150, 75))
    }

    /** Expired on Super 16, whose crystals reach the furthest. */
    @Test fun developsTheSamePixelsWithTheCoarsestGrain() {
        val kit = CameraKit(FilmBody.Super16)
        assertSamePixels(photo(orientation = 1), Look.Expired, Region(1950, 200, 150, 75), "on Super 16", kit = kit)
    }

    @Test fun developsTheSamePixelsInEveryOrientation() {
        for (orientation in 1..8) {
            val file = photo(orientation)
            val (width, height) = if (orientation < 5) LONG to SHORT else SHORT to LONG
            for (region in listOf(
                Region(0, 0, 70, 40),
                Region(width - 70, height - 40, 70, 40),
                Region(width / 2 - 20, height / 2 - 35, 41, 71),
                Region(width - 1, 0, 1, 1),
            )) {
                assertSamePixels(file, Look.Super16, region, "orientation $orientation")
            }
        }
    }

    @Test fun developsTheSamePixelsFromDarkToBright() {
        val file = photo(orientation = 1)
        for (stops in listOf(-3f, 0f, 3f)) {
            val adjustments = Adjustments(stops = stops, kelvin = 4000, glow = 2f, lift = 0.5f)
            assertSamePixels(file, Look.Daylight, Region(1950, 200, 150, 75), "$stops stops", adjustments)
        }
    }

    /** While the GPU has the next band, which it still has to finish before anything is freed. */
    @Test fun stopsBetweenBandsAndCarriesOnAfterwards() {
        val file = photo(orientation = 1)
        val region = Region(1000, 100, 300, 130)
        for (last in 1..3) { // The processor only has three bands of this region.
            val reason = CancellationException()
            var bands = 0
            val thrown = assertThrows("After $last", CancellationException::class.java) {
                NeutralRenderer.renderRegion(file, Look.Super16, grain = true, region = region, onProgress = { done, _ ->
                    bands = done
                    if (done == last) throw reason
                })
            }
            assertSame(reason, thrown)
            assertEquals("It went on", last, bands)
        }
        assertSamePixels(file, Look.Super16, region)
    }

    @Test fun stopsWhenTheCallerGivesUpAndCarriesOnAfterwards() {
        val file = photo(orientation = 1)
        val region = Region(1000, 100, 300, 130)
        for (last in listOf(1, 2, 5, 12)) {
            val reason = CancellationException()
            var count = 0
            val thrown = assertThrows("At $last", CancellationException::class.java) {
                NeutralRenderer.renderRegion(file, Look.Super16, grain = true, region = region) {
                    if (++count == last) throw reason
                }
            }
            assertSame(reason, thrown)
            assertEquals("It went on", last, count)
        }
        assertSamePixels(file, Look.Super16, region)
    }

    /** Only one photo gets the GPU at a time. */
    @Test fun developsTwoPhotosAtOnce() {
        val file = photo(orientation = 1)
        val region = Region(1000, 100, 300, 130)
        val expected = render(file, Look.Super16, region, gpu = false).bitmap
        val pool = Executors.newFixedThreadPool(2)
        try {
            val scans: List<Future<Developed>> = List(4) {
                pool.submit<Developed> { render(file, Look.Super16, region, gpu = true) }
            }
            for (scan in scans) assertTrue("The pixels differ", scan.get().bitmap.sameAs(expected))
            // Whoever came first found it free.
            assertEquals("Not from the GPU", usable, scans.any { it.get().onGpu })
        } finally {
            pool.shutdownNow()
        }
    }

    /** A photo has the GPU until its last band is taken, so another one from in between can't get it. */
    @Test fun developsOnTheProcessorWhileTheGpuIsBusy() {
        val file = photo(orientation = 1)
        val region = Region(1000, 100, 70, 70)
        val expected = render(file, Look.Super16, region, gpu = false).bitmap
        var second: Developed? = null
        val first = render(file, Look.Super16, region, gpu = true) { done, _ ->
            if (done == 1) second = render(file, Look.Super16, region, gpu = true)
        }
        val meanwhile = checkNotNull(second)
        assertEquals("The first photo lost the GPU", usable, first.onGpu)
        assertFalse("Both photos had the GPU", meanwhile.onGpu)
        assertTrue("The first photo differs", first.bitmap.sameAs(expected))
        assertTrue("The second photo differs", meanwhile.bitmap.sameAs(expected))
        assertSamePixels(file, Look.Super16, region, "once it is free again")
    }

    @Test fun hasNoCrystalsFromTheGpuWithoutGrain() {
        val file = photo(orientation = 1)
        for (look in listOf(Look.Neutral, Look.Super16)) {
            var onGpu: Boolean? = null
            NeutralRenderer.renderRegion(
                file, look, grain = false, region = Region(1000, 100, 70, 40),
                onDeveloped = { onGpu = it != GrainBackend.Processor },
            )
            assertEquals("$look", false, onGpu)
        }
    }

    private fun assertSamePixels(
        file: File,
        look: Look,
        region: Region,
        what: String = "",
        adjustments: Adjustments = Adjustments(),
        kit: CameraKit? = null,
    ) {
        val processor = render(file, look, region, gpu = false, adjustments, kit)
        val gpu = render(file, look, region, gpu = true, adjustments, kit)
        assertTrue("$look differs in $region $what", gpu.bitmap.sameAs(processor.bitmap))
        // Or it would have been the same crystals twice.
        assertFalse("Not from the processor in $region $what", processor.onGpu)
        assertEquals("Not from the GPU in $region $what", usable, gpu.onGpu)
    }

    private class Developed(val bitmap: Bitmap, val onGpu: Boolean)

    private fun render(
        file: File,
        look: Look,
        region: Region,
        gpu: Boolean,
        adjustments: Adjustments = Adjustments(),
        kit: CameraKit? = null,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Developed {
        var onGpu: Boolean? = null
        val bitmap = NeutralRenderer.renderRegion(
            file, look, grain = true, adjustments, region,
            backend = if (gpu) null else GrainBackend.Processor, kit = kit, onProgress = onProgress,
            onDeveloped = { onGpu = it != GrainBackend.Processor },
        )
        return Developed(bitmap, checkNotNull(onGpu))
    }

    /** As long as a whole frame, or each pixel would hold more crystals. Its middle is where all patches meet. */
    private fun photo(orientation: Int): File =
        folder.newFile().apply { writeBytes(ChartDng.encode(orientation, across = ACROSS, down = DOWN)) }

    private companion object {
        const val ACROSS = 51
        const val DOWN = 11
        const val LONG = ChartDng.CROP_WIDTH * ACROSS
        const val SHORT = ChartDng.CROP_HEIGHT * DOWN
    }
}
