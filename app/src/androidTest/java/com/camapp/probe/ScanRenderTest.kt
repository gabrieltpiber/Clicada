package com.camapp.probe

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.camapp.probe.image.decodeScaledJpeg
import com.camapp.probe.render.Look
import com.camapp.probe.render.NeutralRenderer
import java.util.concurrent.CancellationException
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

/** What happens to a full-size bitmap once it is rendered. */
class ScanRenderTest {
    private val recipe = Recipe(Look.Silver)

    @Test fun previewsALargeScanLikeItsJpeg() {
        for ((width, height) in listOf(5000 to 1000, 1000 to 5000, 4097 to 300)) {
            val full = halves(width, height)
            val jpeg = jpegOf(full)
            val scan = finishScan(full, recipe)
            assertTrue(full.isRecycled)
            assertArrayEquals(jpeg, scan.jpeg)
            assertEquals(recipe, scan.recipe)
            assertSameLook(decodeScan(recipe, jpeg), scan)
            assertEquals(4096, maxOf(scan.preview.width, scan.preview.height))
        }
    }

    /** Those of the Galaxy S23 count as small. It must not be the very bitmap that is recycled. */
    @Test fun previewsASmallScanAsItIs() {
        for ((width, height) in listOf(120 to 80, 4080 to 3060, 2709 to 4064, 1 to 1)) {
            val full = halves(width, height)
            val jpeg = jpegOf(full)
            val scan = finishScan(full, recipe)
            assertTrue(full.isRecycled)
            assertFalse(scan.preview.asAndroidBitmap().isRecycled)
            assertArrayEquals(jpeg, scan.jpeg)
            assertEquals(width to height, scan.preview.width to scan.preview.height)
            assertSameLook(decodeScan(recipe, jpeg), scan)
        }
    }

    @Test fun recyclesTheBitmapOfAScanThatNobodyWants() {
        for (last in 1..3) {
            val full = halves(120, 80)
            val previews = mutableListOf<Bitmap>()
            var checks = 0
            assertThrows(CancellationException::class.java) {
                finishScan(full, recipe, { previewOf(it).also(previews::add) }) {
                    if (++checks == last) throw CancellationException()
                }
            }
            assertTrue("After check $last", full.isRecycled)
            assertEquals("Previews before check $last", if (last == 3) 1 else 0, previews.size)
            assertTrue("After check $last", previews.all { it.isRecycled })
        }
    }

    @Test fun recyclesTheBitmapOfAScanWithoutAPreview() {
        val full = halves(120, 80)
        assertThrows(OutOfMemoryError::class.java) { finishScan(full, recipe, { throw OutOfMemoryError() }) }
        assertTrue(full.isRecycled)
    }

    @Test fun recyclesTheScaledBitmapIfItCannotBeCopied() {
        val copies = listOf<(Bitmap.Config) -> Bitmap?>(
            { throw OutOfMemoryError() },
            { if (it == Bitmap.Config.HARDWARE) null else throw OutOfMemoryError() },
            { null },
        )
        for ((index, copy) in copies.withIndex()) {
            val full = halves(5000, 1000)
            val scaled = mutableListOf<Bitmap>()
            val widths = mutableSetOf<Int>()
            val failure = runCatching {
                previewOf(full) { bitmap, config ->
                    scaled += bitmap
                    widths += bitmap.width
                    copy(config)
                }
            }.exceptionOrNull()
            assertTrue("Copy $index: $failure", failure is OutOfMemoryError)
            assertEquals("Copy $index", setOf(4096, 2048), widths)
            assertTrue("Copy $index", scaled.all { it !== full && it.isRecycled })
            assertFalse("Copy $index", full.isRecycled) // That is up to finishScan.
            full.recycle()
        }
    }

    /** With a photo of the Galaxy S23, the first try copies the very scan, which has to survive that. */
    @Test fun makesDoWithASmallerPreviewIfMemoryIsShort() {
        for (refuse in listOf<() -> Bitmap?>({ throw OutOfMemoryError() }, { null })) {
            val scan = finishScan(halves(4064, 2709), recipe, { full ->
                previewOf(full) { bitmap, config -> if (bitmap.width > 2048) refuse() else bitmap.copy(config, false) }
            })
            assertEquals(2048 to 1365, scan.preview.width to scan.preview.height)
            assertEquals(4064 to 2709, scan.width to scan.height)
            val (size, decoded) = decodeScaledJpeg(scan.jpeg, 2048f)
            assertSameLook(Scan.Ready(recipe, decoded.asImageBitmap(), size.width, size.height, scan.jpeg), scan)
        }
        val edges = mutableListOf<Float>()
        assertThrows(OutOfMemoryError::class.java) {
            asLargeAsFits<Unit> {
                edges += it
                throw OutOfMemoryError()
            }
        }
        assertEquals(listOf(4096f, 2048f), edges)
    }

    /** Red on the left and blue on the right. */
    private fun halves(width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.RED)
        val right = Paint().apply { color = Color.BLUE }
        Canvas(bitmap).drawRect(width / 2f, 0f, width.toFloat(), height.toFloat(), right)
        return bitmap
    }

    private fun jpegOf(bitmap: Bitmap): ByteArray =
        NeutralRenderer.encodeJpeg(bitmap, JPEG_QUALITY, threads = 1)

    private fun assertSameLook(expected: Scan.Ready, actual: Scan.Ready) {
        assertEquals(expected.width to expected.height, actual.width to actual.height)
        val (one, other) = listOf(expected, actual).map {
            it.preview.asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false)
        }
        assertEquals(one.width to one.height, other.width to other.height)
        for (x in listOf(one.width / 4, one.width * 3 / 4)) for (y in listOf(one.height / 4, one.height * 3 / 4)) {
            val (a, b) = one.getPixel(x, y) to other.getPixel(x, y)
            for (channel in listOf<(Int) -> Int>(Color::red, Color::green, Color::blue)) {
                assertTrue("At $x,$y: ${Color.valueOf(a)}, ${Color.valueOf(b)}", abs(channel(a) - channel(b)) <= 8)
            }
        }
    }
}
