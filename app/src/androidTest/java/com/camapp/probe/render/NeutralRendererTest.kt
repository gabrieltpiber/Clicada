package com.camapp.probe.render

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorSpace
import java.io.File
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Renders negatives from disk to bitmaps through the real parser. */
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
        var checks = 0
        assertThrows(CancellationException::class.java) {
            NeutralRenderer.render(file) {
                checks++
                throw CancellationException()
            }
        }
        assertEquals(1, checks)

        NeutralRenderer.render(file) { checks++ }
        assertEquals(3, checks)
    }

    @Test fun rejectsATruncatedNegative() {
        val whole = ChartDng.encode(orientation = 6)
        val cuts = mapOf(
            "empty" to 0,
            "inside the header" to 6,
            "inside the directory" to 100,
            "inside the pixels" to whole.size / 2,
            "one sample short" to whole.size - 2,
        )
        for ((name, length) in cuts) assertRejected(name, whole.copyOf(length))
    }

    @Test fun rejectsAFileThatIsNotATiff() {
        assertRejected("text", "This is not a negative. ".repeat(100).toByteArray())
    }

    @Test fun rejectsANegativeWithoutTheColourMetadataItNeeds() {
        for ((name, tag) in mapOf(
            "AsShotNeutral" to Tag.AS_SHOT_NEUTRAL,
            "ForwardMatrix1" to Tag.FORWARD_MATRIX_1,
        )) assertRejected("no $name", ChartDng.encode(orientation = 6) { remove(tag) })
    }

    /** Believing either claim would ask for gigabytes. */
    @Test fun rejectsSizesTheFileCannotHoldWithoutAllocatingThem() {
        assertRejected("dimensions", ChartDng.encode(orientation = 6) {
            val side = 65_535
            put(Tag.IMAGE_WIDTH, longs(side))
            put(Tag.IMAGE_LENGTH, longs(side))
            put(Tag.ACTIVE_AREA, longs(0, 0, side, side))
            put(Tag.DEFAULT_CROP_ORIGIN, longs(0, 0))
            put(Tag.DEFAULT_CROP_SIZE, longs(side, side))
        })
        assertRejected("strip count", ChartDng.encode(orientation = 6) {
            put(Tag.STRIP_OFFSETS, getValue(Tag.STRIP_OFFSETS).copy(count = Int.MAX_VALUE))
        })
    }

    private fun render(dng: ByteArray): Bitmap = NeutralRenderer.render(write(dng))

    private fun write(dng: ByteArray): File = folder.newFile().apply { writeBytes(dng) }

    /** Only the documented refusal counts: running out of heap or indexing out of bounds fails the test. */
    private fun assertRejected(name: String, dng: ByteArray) {
        val file = write(dng)
        assertThrows(name, IllegalArgumentException::class.java) { NeutralRenderer.render(file) }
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
