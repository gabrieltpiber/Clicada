package com.camapp.probe.render

import org.junit.Assert.*
import org.junit.Test

class BilinearDemosaicTest {
    private val phases = listOf(
        intArrayOf(0, 1, 1, 2),
        intArrayOf(1, 0, 2, 1),
        intArrayOf(1, 2, 0, 1),
        intArrayOf(2, 1, 1, 0),
    )

    /** Samples a full colour scene through the filter array, as a sensor would. */
    private fun sensor(width: Int, height: Int, pattern: IntArray, scene: (Int, Int, Int) -> Float) =
        BilinearDemosaic(width, height, pattern) { y, dest ->
            assertEquals(width, dest.size)
            for (x in dest.indices) dest[x] = scene(pattern[(y % 2) * 2 + x % 2], x, y)
        }

    private fun BilinearDemosaic.colors(y: Int, left: Int, count: Int): List<FloatArray> =
        List(3) { FloatArray(count) }.also { row(y, left, it[0], it[1], it[2]) }

    @Test fun recoversColourGradientsInEveryPhase() {
        val scene = { channel: Int, x: Int, y: Int ->
            when (channel) {
                0 -> 0.1f + 0.02f * x + 0.01f * y
                1 -> 0.5f - 0.01f * x + 0.03f * y
                else -> 0.9f - 0.03f * x - 0.02f * y
            }
        }
        for (pattern in phases) for (left in 1..2) {
            val demosaic = sensor(10, 8, pattern, scene)
            for (y in 1..6) {
                val colors = demosaic.colors(y, left, 7)
                for (channel in 0..2) for (i in 0 until 7) {
                    assertEquals(scene(channel, left + i, y), colors[channel][i], 1e-5f)
                }
            }
        }
    }

    @Test fun keepsColoursApartUpToTheMosaicBorder() {
        for (pattern in phases) for ((width, height) in listOf(2 to 2, 5 to 7)) {
            val demosaic = sensor(width, height, pattern) { channel, _, _ -> 0.25f * (channel + 1) }
            for (y in 0 until height) {
                val colors = demosaic.colors(y, 0, width)
                for (channel in 0..2) for (value in colors[channel]) {
                    assertEquals(0.25f * (channel + 1), value, 0f)
                }
            }
        }
    }

    @Test fun readsEachRowOnceInOrder() {
        val reads = mutableListOf<Int>()
        val demosaic = BilinearDemosaic(4, 9, phases[0]) { y, _ -> reads.add(y) }
        for (y in 0 until 9) demosaic.colors(y, 0, 4)
        assertEquals((0 until 9).toList(), reads)
    }

    @Test fun rejectsPatternsThatAreNotBayer() {
        for (pattern in listOf(intArrayOf(0, 1, 2, 1), intArrayOf(1, 0, 0, 1), intArrayOf(0, 2, 1, 1))) {
            assertThrows(IllegalArgumentException::class.java) { BilinearDemosaic(4, 4, pattern) { _, _ -> } }
        }
    }
}
