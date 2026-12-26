package com.camapp.probe.render

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorSpace
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Takes negatives from disk to bitmaps through the real engine. Its own tests cover what it makes of them. */
class NeutralRendererTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun standsAQuarterTurnClockwiseNegativeUpright() {
        val bitmap = render(ChartDng.encode(orientation = 6))

        assertSize(ChartDng.CROP_HEIGHT, ChartDng.CROP_WIDTH, bitmap)
        assertChart(
            bitmap,
            Patch.Blue, Patch.Red,
            Patch.Grey, Patch.Green,
        )
    }

    @Test fun standsAQuarterTurnAnticlockwiseNegativeUpright() {
        val bitmap = render(ChartDng.encode(orientation = 8))

        assertSize(ChartDng.CROP_HEIGHT, ChartDng.CROP_WIDTH, bitmap)
        assertChart(
            bitmap,
            Patch.Green, Patch.Grey,
            Patch.Red, Patch.Blue,
        )
    }

    /** The chart's 48 rows take two bands. */
    @Test fun stopsBetweenBandsWhenTheCallerGivesUp() {
        val file = write(ChartDng.encode(orientation = 1))
        for (last in 1..2) {
            val reason = CancellationException()
            var checks = 0
            val thrown = assertThrows(CancellationException::class.java) {
                NeutralRenderer.render(file) { if (++checks == last) throw reason }
            }
            assertSame(reason, thrown)
            assertEquals(last, checks)
        }

        var checks = 0
        NeutralRenderer.render(file) { checks++ }
        assertEquals(2, checks)
    }

    /** Turned upright, the sensor's rows are columns. They still make the bands: 48 of them take two. */
    @Test fun reportsEachBandToTheCallingThread() {
        for (orientation in listOf(1, 6)) {
            val file = write(ChartDng.encode(orientation))
            val caller = Thread.currentThread()
            val reports = mutableListOf<Pair<Int, Int>>()
            var checks = 0
            NeutralRenderer.render(file, Look.Neutral, onProgress = { done, total ->
                assertSame(caller, Thread.currentThread())
                assertEquals("Checks before band $done", done, checks)
                reports += done to total
            }) { checks++ }
            assertEquals("Orientation $orientation", listOf(1 to 2, 2 to 2), reports)
        }
    }

    @Test fun passesOnWhatTheReportThrows() {
        val file = write(ChartDng.encode(orientation = 1))
        for (look in listOf(Look.Neutral, Look.Tungsten)) {
            val reason = CancellationException()
            var reports = 0
            val thrown = assertThrows("$look", CancellationException::class.java) {
                NeutralRenderer.render(file, look, threads = 1, onProgress = { _, _ ->
                    reports++
                    throw reason
                })
            }
            assertSame(reason, thrown)
            assertEquals("$look went on", 1, reports)
        }
    }

    @Test fun refusesThreadsItCannotWorkOn() {
        val file = write(ChartDng.encode(orientation = 1))
        val region = Region(0, 0, 9, 9)
        for (look in listOf(Look.Neutral, Look.Tungsten)) {
            for (threads in listOf(0, -1, 9, Int.MIN_VALUE, Int.MAX_VALUE)) {
                val renders = listOf<(() -> Unit) -> Bitmap>(
                    { NeutralRenderer.render(file, look, threads = threads, checkActive = it) },
                    { NeutralRenderer.renderRegion(file, look, region = region, threads = threads, checkActive = it) },
                )
                for (render in renders) {
                    var checks = 0
                    val refusal = assertThrows(IllegalArgumentException::class.java) { render { checks++ } }
                    assertEquals("A photo develops on 1 to 8 threads, not $threads.", refusal.message)
                    assertEquals("$look had begun", 0, checks)
                }
            }
            for (threads in listOf(1, 8)) NeutralRenderer.render(file, look, threads = threads)
        }
    }

    @Test fun refusesATruncatedNegative() {
        val whole = ChartDng.encode(orientation = 6)
        val cuts = mapOf(
            0 to "The DNG is incomplete.",
            6 to "The DNG is incomplete.",
            100 to "The DNG is incomplete.", // Inside the directory.
            whole.size / 2 to "The DNG is incomplete: strip 13 lies outside the file.",
            whole.size - 2 to "The DNG is incomplete: strip 31 lies outside the file.",
        )
        for ((length, reason) in cuts) assertRefused(reason, whole.copyOf(length))
    }

    @Test fun refusesAFileThatIsNotATiff() {
        assertRefused("This isn't a DNG file.", "This is not a negative. ".repeat(100).toByteArray())
    }

    @Test fun refusesANegativeWithoutTheColourMetadataItNeeds() {
        for ((name, tag) in mapOf(
            "AsShotNeutral" to Tag.AS_SHOT_NEUTRAL,
            "ForwardMatrix1" to Tag.FORWARD_MATRIX_1,
        )) assertRefused(
            "The DNG has no $name, which its colour depends on.",
            ChartDng.encode(orientation = 6) { remove(tag) },
        )
    }

    /** Believing either claim would ask for gigabytes. */
    @Test fun refusesSizesTheFileCannotHoldWithoutAllocatingThem() {
        assertRefused(
            "The mosaic is 65535x65535. At most 8192 pixels a side and 16 megapixels are supported.",
            ChartDng.encode(orientation = 6) {
                val side = 65_535
                put(Tag.IMAGE_WIDTH, longs(side))
                put(Tag.IMAGE_LENGTH, longs(side))
                put(Tag.ACTIVE_AREA, longs(0, 0, side, side))
                put(Tag.DEFAULT_CROP_ORIGIN, longs(0, 0))
                put(Tag.DEFAULT_CROP_SIZE, longs(side, side))
            },
        )
        assertRefused(
            "StripOffsets has 2147483647 values instead of 32.",
            ChartDng.encode(orientation = 6) {
                put(Tag.STRIP_OFFSETS, getValue(Tag.STRIP_OFFSETS).copy(count = Int.MAX_VALUE))
            },
        )
    }

    @Test fun reportsAFileThatCannotBeReadAsAnIoFailure() {
        for (file in listOf(File(folder.root, "missing.dng"), folder.root)) {
            assertThrows(IOException::class.java) { NeutralRenderer.check(file) }
            assertThrows(IOException::class.java) { NeutralRenderer.render(file) }
        }
    }

    private fun render(dng: ByteArray): Bitmap = NeutralRenderer.render(write(dng))

    private fun write(dng: ByteArray): File = folder.newFile().apply { writeBytes(dng) }

    /** An import is checked without rendering it, so both must refuse alike and say the same. */
    private fun assertRefused(reason: String, dng: ByteArray) {
        val file = write(dng)
        for (attempt in listOf(NeutralRenderer::check, { NeutralRenderer.render(it) })) {
            assertEquals(reason, assertThrows(reason, IllegalArgumentException::class.java) { attempt(file) }.message)
        }
    }

    private fun assertSize(width: Int, height: Int, bitmap: Bitmap) =
        assertEquals("${width}x$height", "${bitmap.width}x${bitmap.height}")

    private fun assertChart(
        bitmap: Bitmap,
        topLeft: Patch, topRight: Patch,
        bottomLeft: Patch, bottomRight: Patch,
    ) {
        assertEquals(ColorSpace.get(ColorSpace.Named.SRGB), bitmap.colorSpace)
        val midX = bitmap.width / 2
        val midY = bitmap.height / 2
        assertPatch(topLeft, bitmap, 0, 0)
        assertPatch(topRight, bitmap, midX, 0)
        assertPatch(bottomLeft, bitmap, 0, midY)
        assertPatch(bottomRight, bitmap, midX, midY)
    }

    /**
     * Checks a quarter of the bitmap, leaving out a border where demosaicing blends neighbours.
     * Only hue is asserted, so the tone curve stays free to change.
     */
    private fun assertPatch(patch: Patch, bitmap: Bitmap, left: Int, top: Int) {
        val border = 4
        for (y in top + border until top + bitmap.height / 2 - border) {
            for (x in left + border until left + bitmap.width / 2 - border) {
                val pixel = bitmap.getPixel(x, y)
                val red = Color.red(pixel)
                val green = Color.green(pixel)
                val blue = Color.blue(pixel)
                val matches = when (patch) {
                    Patch.Red -> red - maxOf(green, blue) >= 40
                    Patch.Green -> green - maxOf(red, blue) >= 40
                    Patch.Blue -> blue - maxOf(red, green) >= 40
                    Patch.Grey -> maxOf(red, green, blue) - minOf(red, green, blue) <= 6 && green in 32..223
                }
                assertTrue("Expected $patch at $x,$y but was rgb($red, $green, $blue)", matches)
            }
        }
    }
}
