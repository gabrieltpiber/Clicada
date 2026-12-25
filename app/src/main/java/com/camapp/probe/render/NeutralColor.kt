package com.camapp.probe.render

import kotlin.math.pow
import kotlin.math.roundToInt

/** The white that [D50_TO_SRGB] turns into equal red, green and blue. The DNG's own D50 is rounded differently. */
private val D50 = floatArrayOf(0.96422f, 1f, 0.82521f)

/** XYZ relative to D50, Bradford adapted to the D65 white of linear sRGB. */
private val D50_TO_SRGB = floatArrayOf(
    3.1338561f, -1.6168667f, -0.4906146f,
    -0.9787684f, 1.9161415f, 0.0334540f,
    0.0719453f, -0.2289914f, 1.4052427f,
)

private const val TRANSFER_STEPS = 16384
private val TRANSFER = ByteArray(TRANSFER_STEPS + 1) {
    val linear = it / TRANSFER_STEPS.toDouble()
    val encoded = if (linear <= 0.0031308) linear * 12.92 else 1.055 * linear.pow(1 / 2.4) - 0.055
    (encoded * 255).roundToInt().toByte()
}

/**
 * Turns linear camera colour into opaque sRGB: as-shot white balance, the camera's forward matrix
 * and its baseline exposure, with no tone curve or look on top.
 */
internal class NeutralColor(neutral: FloatArray, forwardMatrix: FloatArray, baselineExposure: Float) {
    private val balance: FloatArray
    private val toSrgb: FloatArray

    init {
        require(neutral.size == 3 && neutral.all { it.isFinite() && it > 0f }) {
            "Invalid as-shot neutral: ${neutral.joinToString()}"
        }
        // The strongest channel keeps unit gain, so every channel of a clipped highlight reaches 1.
        val strongest = neutral.max()
        balance = FloatArray(3) { strongest / neutral[it] }

        require(forwardMatrix.size == 9 && forwardMatrix.all { it.isFinite() }) { "Invalid forward matrix" }
        val whites = FloatArray(3) { forwardMatrix[it * 3] + forwardMatrix[it * 3 + 1] + forwardMatrix[it * 3 + 2] }
        require(whites.all { it > 0f }) { "Forward matrix has no white point" }
        // Rescaling makes camera white land exactly on this D50, so neutrals stay neutral.
        val toD50 = FloatArray(9) { forwardMatrix[it] * D50[it / 3] / whites[it / 3] }

        require(baselineExposure.isFinite()) { "Invalid baseline exposure" }
        val exposure = 2f.pow(baselineExposure)
        toSrgb = FloatArray(9) {
            val row = it / 3 * 3
            val column = it % 3
            exposure * (D50_TO_SRGB[row] * toD50[column] +
                D50_TO_SRGB[row + 1] * toD50[column + 3] +
                D50_TO_SRGB[row + 2] * toD50[column + 6])
        }
    }

    /** Writes one pixel per sample to [out], from [offset] on and [step] entries apart. */
    fun row(red: FloatArray, green: FloatArray, blue: FloatArray, out: IntArray, offset: Int, step: Int) {
        val balanceR = balance[0]
        val balanceG = balance[1]
        val balanceB = balance[2]
        val rr = toSrgb[0]; val rg = toSrgb[1]; val rb = toSrgb[2]
        val gr = toSrgb[3]; val gg = toSrgb[4]; val gb = toSrgb[5]
        val br = toSrgb[6]; val bg = toSrgb[7]; val bb = toSrgb[8]
        val transfer = TRANSFER
        var at = offset
        for (i in red.indices) {
            // Clipping balanced channels together keeps blown highlights white instead of magenta.
            val r = minOf(red[i] * balanceR, 1f)
            val g = minOf(green[i] * balanceG, 1f)
            val b = minOf(blue[i] * balanceB, 1f)
            out[at] = (0xFF shl 24) or
                (encode(transfer, rr * r + rg * g + rb * b) shl 16) or
                (encode(transfer, gr * r + gg * g + gb * b) shl 8) or
                encode(transfer, br * r + bg * g + bb * b)
            at += step
        }
    }
}

@Suppress("NOTHING_TO_INLINE")
private inline fun encode(transfer: ByteArray, linear: Float): Int {
    val index = when {
        linear >= 1f -> TRANSFER_STEPS
        linear > 0f -> (linear * TRANSFER_STEPS + 0.5f).toInt()
        else -> 0
    }
    return transfer[index].toInt() and 0xFF
}
