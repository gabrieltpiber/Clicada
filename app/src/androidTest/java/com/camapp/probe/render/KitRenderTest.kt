package com.camapp.probe.render

import android.graphics.Bitmap
import com.camapp.probe.Recipe
import com.camapp.probe.renderJpeg
import com.camapp.probe.renderRegion
import com.camapp.probe.renderScan
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Takes camera kits through the real engine. Its own tests look closer at every format, aspect and lens. */
class KitRenderTest {
    @get:Rule val folder = TemporaryFolder()

    /** The chart is 240 x 144 as stored. */
    @Test fun seesWhatItsFrameHasRoomFor() {
        val sizes = mapOf(
            Aspect.Full to listOf(240 to 144, 144 to 240),
            Aspect.ThreeTwo to listOf(216 to 144, 144 to 216),
            Aspect.FourFive to listOf(180 to 144, 144 to 180),
            Aspect.Square to listOf(144 to 144, 144 to 144),
            Aspect.Wide to listOf(240 to 135, 135 to 240),
        )
        for ((at, orientation) in listOf(1, 6).withIndex()) {
            val file = write(chart(orientation))
            for (look in listOf(Look.Neutral, Look.Daylight)) for (aspect in Aspect.entries) {
                for ((focalMm, body) in CameraKit.FOCALS zip FilmBody.entries) {
                    val scan = NeutralRenderer.render(file, look, kit = CameraKit(body, focalMm = focalMm, aspect = aspect))
                    val (width, height) = sizes.getValue(aspect)[at]
                    val expected = width * 35 / focalMm to height * 35 / focalMm
                    assertEquals("$look, $aspect on $body, $focalMm mm", expected, scan.width to scan.height)
                }
            }
        }
    }

    /** Whatever the film is, it only changes the grain. */
    @Test fun everyFilmSeesTheWholePhoto() {
        val file = write(chart(orientation = 6))
        val whole = NeutralRenderer.render(file, Look.Neutral)
        for (body in FilmBody.entries) {
            assertTrue("$body", whole.sameAs(NeutralRenderer.render(file, Look.Neutral, kit = CameraKit(body))))
        }
    }

    /** Each side has its own numbers for the lenses, so a wrong one could still pass for another. */
    @Test fun drawsWithEveryLensOnFilmAndWithout() {
        val file = write(chart(orientation = 1))
        for (look in listOf(Look.Neutral, Look.Daylight)) {
            val scans = Optic.entries.associateWith {
                NeutralRenderer.render(file, look, kit = CameraKit(FilmBody.MediumFormat, it, aspect = Aspect.Square))
            }
            val standard = scans.getValue(Optic.Standard)
            val whole = NeutralRenderer.render(file, look)
            if (look == Look.Neutral) {
                val seen = Region((whole.width - 144) / 2, 0, 144, 144)
                assertArrayEquals(whole.pixels(seen), standard.pixels())
            }
            fun brightness(optic: Optic) =
                scans.getValue(optic).getColor(1, 1).let { it.red() + it.green() + it.blue() }
            assertFalse("$look", standard.sameAs(scans.getValue(Optic.SoftFocus)))
            for (dark in listOf(Optic.VintageCompact, Optic.PlasticGlass)) {
                assertTrue("$look, $dark", brightness(dark) < brightness(Optic.Standard))
            }
            assertTrue("$look", brightness(Optic.PlasticGlass) < brightness(Optic.VintageCompact))
        }
    }

    @Test fun showsTheSameInAPartOfTheScan() {
        val file = write(chart(orientation = 6))
        for (look in listOf(Look.Neutral, Look.NightCity)) for (optic in Optic.entries) {
            val recipe = Recipe(look, kit = CameraKit(FilmBody.HalfFrame, optic, focalMm = 50, Aspect.FourFive))
            val whole = NeutralRenderer.render(file, look, kit = recipe.kit)
            for ((left, top) in listOf(0 to 0, 30 to 41, whole.width - 33 to whole.height - 29)) {
                val region = Region(left, top, 33, 29)
                val part = renderRegion(file, recipe, region, checkActive = {})
                assertArrayEquals("$recipe, $region", whole.pixels(region), part.pixels())
            }
            val outside = Region(whole.width, 0, 1, 1)
            assertThrows(IllegalArgumentException::class.java) { renderRegion(file, recipe, outside, checkActive = {}) }
        }
    }

    @Test fun savesWhatItShows() {
        val file = write(chart(orientation = 1))
        for (look in listOf(Look.Neutral, Look.Silver)) {
            val recipe = Recipe(look, kit = CameraKit(FilmBody.MediumFormat, Optic.PlasticGlass, focalMm = 70, Aspect.Square))
            val scan = renderScan(file, recipe, checkActive = {})
            assertEquals("$look", 72 to 72, scan.width to scan.height)
            assertArrayEquals("$look", renderJpeg(file, recipe, checkActive = {}), scan.jpeg)
            assertFalse("$look", renderJpeg(file, Recipe(look), checkActive = {}).contentEquals(scan.jpeg))
        }
    }

    /**
     * Each format has crystals of its own size, which the GPU gets to know apart from the look's. Where it isn't used,
     * such as on the emulator, both renders come from the processor. Rust tests compare more of every format.
     * Expired on Super 16 has the coarsest grain that there is.
     */
    @Test fun growsTheSameCrystalsOnTheGpuAndInAPart() {
        val file = write(ChartDng.encode(orientation = 1, across = 13, down = 21))
        val usable = NeutralRenderer.grainsOnGpu()
        for ((look, kit, size) in listOf(
            Triple(Look.Daylight, CameraKit(FilmBody.HalfFrame), 1040 to 1008),
            Triple(Look.Daylight, CameraKit(FilmBody.MediumFormat, aspect = Aspect.Square), 1008 to 1008),
            Triple(Look.Expired, CameraKit(FilmBody.Super16), 1040 to 1008),
        )) {
            val body = kit.body
            // Around the middle of the chart, where all patches meet. A whole scan would take far too long.
            val around = Region(size.first / 2 - 20, size.second / 2 - 18, width = 40, height = 36)
            val inside = Region(left = 9, top = 7, width = 21, height = 17)
            fun render(region: Region, grain: Boolean, gpu: Boolean): Bitmap {
                var onGpu: Boolean? = null
                val part = NeutralRenderer.renderRegion(
                    file, look, grain, region = region,
                    backend = if (gpu) null else GrainBackend.Processor, kit = kit,
                    onDeveloped = { onGpu = it != GrainBackend.Processor },
                )
                assertEquals("$body, grain $grain, GPU $gpu", grain && gpu && usable, onGpu)
                return part
            }
            val processor = render(around, grain = true, gpu = false)
            assertArrayEquals("$body on the GPU", processor.pixels(), render(around, grain = true, gpu = true).pixels())
            val part = Region(around.left + inside.left, around.top + inside.top, inside.width, inside.height)
            for (gpu in listOf(false, true)) {
                assertArrayEquals(
                    "$body in a part, GPU $gpu",
                    processor.pixels(inside),
                    render(part, grain = true, gpu = gpu).pixels(),
                )
            }
            assertFalse("$body has no grain", processor.sameAs(render(around, grain = false, gpu = false)))
        }
        assertEquals("The GPU failed", usable, NeutralRenderer.grainsOnGpu())
    }

    private fun chart(orientation: Int) = ChartDng.encode(orientation, across = 3, down = 3)

    private fun write(dng: ByteArray): File = folder.newFile().apply { writeBytes(dng) }

    private fun Bitmap.pixels(region: Region = Region(0, 0, width, height)): IntArray =
        IntArray(region.width * region.height).also {
            getPixels(it, 0, region.width, region.left, region.top, region.width, region.height)
        }
}
