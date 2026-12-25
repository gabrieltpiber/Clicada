package com.camapp.probe.render

import java.util.concurrent.CancellationException
import kotlin.math.pow
import org.junit.Assert.*
import org.junit.Test

class ScanTest {
    /** Collects bands the way a bitmap does, and insists that they tile the frame. */
    private class Canvas(val width: Int, val height: Int) {
        val pixels = arrayOfNulls<Int>(width * height)

        fun place(source: IntArray, band: Band) {
            for (y in 0 until band.height) for (x in 0 until band.width) {
                val at = (band.top + y) * width + band.left + x
                assertNull(pixels[at])
                pixels[at] = source[y * band.width + x]
            }
        }
    }

    @Test fun uprightsEveryExifOrientation() {
        val source = listOf("abc", "def")
        val expected = mapOf(
            1 to "abc/def", 2 to "cba/fed", 3 to "fed/cba", 4 to "def/abc",
            5 to "ad/be/cf", 6 to "da/eb/fc", 7 to "fc/eb/da", 8 to "cf/be/ad",
        )
        for ((orientation, picture) in expected) for (bandRows in 1..2) {
            val upright = Upright(orientation, 3, 2)
            val canvas = Canvas(upright.width, upright.height)
            for (first in 0 until 2 step bandRows) {
                val band = upright.band(first, bandRows)
                val pixels = IntArray(3 * bandRows)
                for (row in 0 until bandRows) for (x in 0 until 3) {
                    pixels[band.origin + row * band.rowStep + x * band.columnStep] = source[first + row][x].code
                }
                canvas.place(pixels, band)
            }
            val rows = canvas.pixels.map { it!!.toChar() }.chunked(upright.width) { it.joinToString("") }
            assertEquals("orientation $orientation", picture, rows.joinToString("/"))
        }
    }

    private val greyMatrix = floatArrayOf(446f, 394f, 146f, 227f, 734f, 62f, 14f, 99f, 731f)
        .map { it / 1024 }.toFloatArray()

    private var lastRowRead = -1

    private fun scanner(left: Int, top: Int, upright: Upright, place: (IntArray, Band) -> Unit) = scan(
        BilinearDemosaic(20, 90, intArrayOf(1, 2, 0, 1)) { y, dest ->
            lastRowRead = maxOf(lastRowRead, y)
            for (x in dest.indices) dest[x] = grey(x, y)
        },
        NeutralColor(floatArrayOf(1f, 1f, 1f), greyMatrix, 0f),
        left, top, upright, place,
    )

    private fun grey(x: Int, y: Int) = 0.05f + 0.02f * x + 0.005f * y

    @Test fun scansOnlyTheCropAcrossSeveralBands() {
        val upright = Upright(6, 11, 71)
        val canvas = Canvas(upright.width, upright.height)
        scanner(3, 5, upright, canvas::place)

        assertEquals(71, canvas.width)
        assertEquals(11, canvas.height)
        for (y in 0 until 71) for (x in 0 until 11) {
            val pixel = canvas.pixels[x * 71 + (70 - y)]!!
            val level = 255 * (1.055 * grey(3 + x, 5 + y).toDouble().pow(1 / 2.4) - 0.055)
            assertEquals(255, pixel ushr 24)
            for (shift in listOf(16, 8, 0)) assertEquals(level, (pixel shr shift and 0xFF).toDouble(), 0.6)
        }
    }

    @Test fun stopsReadingWhenABandIsRefused() {
        val upright = Upright(1, 11, 71)
        var bands = 0
        assertThrows(CancellationException::class.java) {
            scanner(3, 5, upright) { _, _ -> if (++bands == 2) throw CancellationException() }
        }
        assertEquals(2, bands)
        // Two bands of 32 rows end at mosaic row 68, and demosaicing needs one row more.
        assertEquals(69, lastRowRead)
    }

    @Test fun rejectsCropsOutsideTheMosaic() {
        assertThrows(IllegalArgumentException::class.java) { scanner(10, 0, Upright(1, 11, 4)) { _, _ -> } }
        assertThrows(IllegalArgumentException::class.java) { scanner(0, 87, Upright(1, 11, 4)) { _, _ -> } }
        assertThrows(IllegalArgumentException::class.java) { scanner(-1, 0, Upright(1, 11, 4)) { _, _ -> } }
    }
}
