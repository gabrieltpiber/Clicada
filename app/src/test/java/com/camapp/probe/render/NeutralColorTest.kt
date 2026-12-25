package com.camapp.probe.render

import org.junit.Assert.*
import org.junit.Test

class NeutralColorTest {
    /** Published linear sRGB to D50 XYZ matrix: a camera whose primaries are exactly sRGB. */
    private val srgbCamera = floatArrayOf(
        0.4360747f, 0.3850649f, 0.1430804f,
        0.2225045f, 0.7168786f, 0.0606169f,
        0.0139322f, 0.0971045f, 0.7141733f,
    )

    /** ForwardMatrix1 as Camera2 writes it, whose rows only approximately add up to D50. */
    private val coarseCamera = floatArrayOf(446f, 394f, 146f, 227f, 734f, 62f, 14f, 99f, 731f)
        .map { it / 1024 }.toFloatArray()

    private fun NeutralColor.develop(red: Float, green: Float, blue: Float): List<Int> {
        val out = IntArray(1)
        row(floatArrayOf(red), floatArrayOf(green), floatArrayOf(blue), out, 0, 1)
        return listOf(out[0] ushr 24, out[0] shr 16 and 0xFF, out[0] shr 8 and 0xFF, out[0] and 0xFF)
    }

    @Test fun encodesKnownSrgbValues() {
        val color = NeutralColor(floatArrayOf(1f, 1f, 1f), srgbCamera, 0f)
        assertEquals(listOf(255, 0, 0, 0), color.develop(0f, 0f, 0f))
        assertEquals(listOf(255, 118, 118, 118), color.develop(0.18f, 0.18f, 0.18f))
        assertEquals(listOf(255, 255, 255, 255), color.develop(1f, 1f, 1f))
        assertEquals(listOf(255, 188, 118, 0), color.develop(0.5f, 0.18f, 0f))
        assertEquals(listOf(255, 0, 188, 118), color.develop(0f, 0.5f, 0.18f))
    }

    @Test fun rendersTheAsShotNeutralGrey() {
        val color = NeutralColor(floatArrayOf(0.5f, 1f, 0.6f), coarseCamera, 0f)
        assertEquals(listOf(255, 118, 118, 118), color.develop(0.09f, 0.18f, 0.108f))
    }

    @Test fun ignoresTheScaleOfTheNeutral() {
        val color = NeutralColor(floatArrayOf(255f, 255f, 255f), coarseCamera, 0f)
        assertEquals(listOf(255, 118, 118, 118), color.develop(0.18f, 0.18f, 0.18f))
    }

    @Test fun keepsClippedHighlightsWhite() {
        val color = NeutralColor(floatArrayOf(0.5f, 1f, 0.6f), coarseCamera, 0f)
        assertEquals(listOf(255, 255, 255, 255), color.develop(1f, 1f, 1f))
        assertEquals(listOf(255, 255, 255, 255), color.develop(1.7f, 1.4f, 1.5f))
    }

    @Test fun appliesBaselineExposureInStops() {
        val neutral = floatArrayOf(1f, 1f, 1f)
        assertEquals(listOf(255, 162, 162, 162), NeutralColor(neutral, coarseCamera, 1f).develop(0.18f, 0.18f, 0.18f))
        assertEquals(listOf(255, 118, 118, 118), NeutralColor(neutral, coarseCamera, -1f).develop(0.36f, 0.36f, 0.36f))
        assertEquals(listOf(255, 255, 255, 255), NeutralColor(neutral, coarseCamera, 4f).develop(0.18f, 0.18f, 0.18f))
    }

    @Test fun clampsNoiseBelowBlack() {
        val color = NeutralColor(floatArrayOf(1f, 1f, 1f), coarseCamera, 0f)
        assertEquals(listOf(255, 0, 0, 0), color.develop(-0.01f, -0.02f, -0.01f))
    }

    @Test fun rejectsUnusableMetadata() {
        val neutral = floatArrayOf(1f, 1f, 1f)
        assertThrows(IllegalArgumentException::class.java) { NeutralColor(floatArrayOf(1f, 0f, 1f), coarseCamera, 0f) }
        assertThrows(IllegalArgumentException::class.java) { NeutralColor(neutral, FloatArray(9), 0f) }
        assertThrows(IllegalArgumentException::class.java) { NeutralColor(neutral, coarseCamera, Float.NaN) }
    }
}
