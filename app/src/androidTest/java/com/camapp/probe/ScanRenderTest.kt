package com.camapp.probe

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.graphics.asAndroidBitmap
import com.camapp.probe.render.Look
import java.io.ByteArrayOutputStream
import java.util.concurrent.CancellationException
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

/** What happens to a full-size bitmap once it is rendered. */
class ScanRenderTest {
    private val recipe = Recipe(Look.Silver)

    @Test fun previewsALargeScanLikeItsJpeg() {
        for ((width, height) in listOf(3000 to 1000, 1000 to 3000, 4080 to 3060)) {
            val full = halves(width, height)
            val jpeg = jpegOf(full)
            val scan = finishScan(full, recipe)
            assertTrue(full.isRecycled)
            assertArrayEquals(jpeg, scan.jpeg)
            assertEquals(recipe, scan.recipe)
            assertSameLook(decodeScan(recipe, jpeg), scan)
            assertEquals(2048, maxOf(scan.preview.width, scan.preview.height))
        }
    }

    /** It must not be the very bitmap that is recycled. */
    @Test fun previewsASmallScanAsItIs() {
        for ((width, height) in listOf(120 to 80, 2048 to 1536, 1 to 1)) {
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
            val full = halves(3000, 1000)
            var scaled: Bitmap? = null
            val failure = runCatching {
                previewOf(full) { bitmap, config ->
                    scaled = bitmap
                    copy(config)
                }
            }.exceptionOrNull()
            assertTrue("Copy $index: $failure", failure is OutOfMemoryError || failure is IllegalStateException)
            assertNotSame(full, scaled)
            assertTrue("Copy $index", scaled!!.isRecycled)
            assertFalse("Copy $index", full.isRecycled) // That is up to finishScan.
            full.recycle()
        }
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
        ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }.toByteArray()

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
