package com.camapp.probe.raw

import kotlin.math.abs
import kotlin.math.hypot

/** 16-bit samples span 16 stops. Any more compensation would leave only black or only white. */
private const val MAX_EXPOSURE_STOPS = 16.0

/** XYZ of the white that forward matrices are relative to, rounded as in the DNG specification. */
private val D50 = doubleArrayOf(0.9642, 1.0, 0.8249)

/** Below this share of the largest possible determinant, a matrix no longer tells colours apart. */
private const val MIN_INDEPENDENCE = 1e-6

/** Halvings that settle the light far beyond the precision of the matrices. */
private const val BISECTIONS = 40

/** EXIF light sources and the kelvin that Adobe's DNG SDK gives them, so blends agree with its own. */
private val LIGHT_SOURCES = mapOf(
    1 to 5500.0, // Daylight
    2 to 4150.0, // Fluorescent
    3 to 2850.0, // Tungsten
    4 to 5500.0, // Flash
    9 to 5500.0, // Fine weather
    10 to 6500.0, // Cloudy weather
    11 to 7500.0, // Shade
    12 to 6400.0, // Daylight fluorescent
    13 to 5050.0, // Day white fluorescent
    14 to 4150.0, // Cool white fluorescent
    15 to 3525.0, // White fluorescent
    16 to 2925.0, // Warm white fluorescent
    17 to 2850.0, // Standard light A
    18 to 5500.0, // Standard light B
    19 to 6500.0, // Standard light C
    20 to 5500.0, // D55
    21 to 6500.0, // D65
    22 to 7500.0, // D75
    23 to 5000.0, // D50
    24 to 3200.0, // ISO studio tungsten
)

/** The camera's red, green and blue response to a neutral. */
internal fun Tiff.Directory.asShotNeutral(): FloatArray =
    positive(Tag.AsShotNeutral, colors(Tag.AsShotNeutral, 3)).toFloats()

/** Exposure compensation in stops. */
internal fun Tiff.Directory.baselineExposure(): Float {
    val stops = numbers(Tag.BaselineExposure, 1)?.single() ?: 0.0
    require(abs(stops) <= MAX_EXPOSURE_STOPS) { "${Tag.BaselineExposure} is out of range." }
    return stops.toFloat()
}

/**
 * The matrix from white-balanced camera colour to XYZ relative to D50, blended for the light that
 * [neutral] was shot under when the camera was calibrated for two.
 *
 * AnalogBalance and CameraCalibration scale the neutral and the colour alike. While they are diagonal
 * they cancel out of the balanced colour, and only help to tell which light it was.
 */
internal fun Tiff.Directory.forwardMatrix(neutral: FloatArray): FloatArray {
    for (tag in listOf(Tag.CalibrationIlluminant3, Tag.ColorMatrix3, Tag.ForwardMatrix3)) {
        require(tag !in this) { "The DNG has $tag. Colour calibrated for three lights isn't supported." }
    }
    val balance = positive(Tag.AnalogBalance, numbers(Tag.AnalogBalance, 3) ?: doubleArrayOf(1.0, 1.0, 1.0))
    val response = cameraResponse(Tag.CameraCalibration1)
    val matrix = whitePreserving(Tag.ForwardMatrix1)
    if (listOf(Tag.CalibrationIlluminant2, Tag.ColorMatrix2, Tag.ForwardMatrix2).none { it in this }) {
        return matrix.toFloats()
    }

    val (cool, warm) = listOf(
        Calibration(mired(Tag.CalibrationIlluminant1), colors(Tag.ColorMatrix1, 9), response, matrix),
        Calibration(
            mired(Tag.CalibrationIlluminant2),
            colors(Tag.ColorMatrix2, 9),
            cameraResponse(Tag.CameraCalibration2),
            whitePreserving(Tag.ForwardMatrix2),
        ),
    ).sortedBy { it.mired }
    require(cool.mired < warm.mired) {
        "${Tag.CalibrationIlluminant1} and ${Tag.CalibrationIlluminant2} have the same colour temperature."
    }
    val warmth = warmth(DoubleArray(3) { neutral[it] / balance[it] }, cool, warm)
    return mix(cool.forwardMatrix, warm.forwardMatrix, warmth).toFloats()
}

/** What the camera's maker measured under one light. */
private class Calibration(
    /** The light's inverse colour temperature, in millionths per kelvin. Warmer light has more. */
    val mired: Double,
    /** From XYZ to the colour of a reference camera. */
    val colorMatrix: DoubleArray,
    /** How strongly each channel of this camera responds compared to the reference. */
    val response: DoubleArray,
    val forwardMatrix: DoubleArray,
)

/**
 * Where the light that makes [neutral] look white lies between [cool] at 0 and [warm] at 1. DNG 1.2
 * and later define the scale as linear in inverse colour temperature, ending at the calibrations.
 *
 * Telling the light takes the blended matrices, and blending them takes the light. The specification
 * iterates from a guess, which can end up swinging between two answers. Halving the interval looks
 * for the same solution and always settles.
 */
private fun warmth(neutral: DoubleArray, cool: Calibration, warm: Calibration): Double {
    fun isWarmerThan(position: Double): Boolean {
        val response = mix(cool.response, warm.response, position)
        val white = solve(
            mix(cool.colorMatrix, warm.colorMatrix, position),
            DoubleArray(3) { neutral[it] / response[it] },
        )
        return isWarmer(white, cool.mired + (warm.mired - cool.mired) * position)
    }
    if (!isWarmerThan(0.0)) return 0.0
    if (isWarmerThan(1.0)) return 1.0
    var low = 0.0
    var high = 1.0
    repeat(BISECTIONS) {
        val middle = (low + high) / 2
        if (isWarmerThan(middle)) low = middle else high = middle
    }
    return low
}

/**
 * Whether a light of colour [xyz] has a lower correlated temperature than [mired]. Lights of one
 * correlated temperature lie on a line that crosses the black body curve at a right angle in the CIE
 * 1960 diagram, so this asks on which side of that line the light falls.
 */
private fun isWarmer(xyz: DoubleArray, mired: Double): Boolean {
    val (x, y, z) = xyz
    val sum = x + 15 * y + 3 * z
    require(y > 0 && sum > 0) { "${Tag.AsShotNeutral} and the DNG's colour matrices don't describe a visible light." }
    val (u, v) = blackBody(mired)
    val (coolerU, coolerV) = blackBody(mired - 1)
    val (warmerU, warmerV) = blackBody(mired + 1)
    return (4 * x / sum - u) * (warmerU - coolerU) + (6 * y / sum - v) * (warmerV - coolerV) > 0
}

/** CIE 1960 u and v of a black body, as approximated by Krystek (1985) from 1000 K to 15000 K. */
private fun blackBody(mired: Double): DoubleArray {
    val t = 1e6 / mired
    return doubleArrayOf(
        (0.860117757 + 1.54118254e-4 * t + 1.28641212e-7 * t * t) /
            (1 + 8.42420235e-4 * t + 7.08145163e-7 * t * t),
        (0.317398726 + 4.22806245e-5 * t + 4.20481691e-8 * t * t) /
            (1 - 2.89741816e-5 * t + 1.61456053e-7 * t * t),
    )
}

private fun Tiff.Directory.mired(tag: Tag): Double {
    val source = whole(tag)
    return 1e6 / requireNotNull(LIGHT_SOURCES[source]) { "$tag is light source $source, which isn't supported." }
}

/** A forward matrix, rescaled so camera white lands on D50, which coarse rationals only come close to. */
private fun Tiff.Directory.whitePreserving(tag: Tag): DoubleArray {
    val matrix = colors(tag, 9)
    val whites = DoubleArray(3) { matrix[it * 3] + matrix[it * 3 + 1] + matrix[it * 3 + 2] }
    require(whites.all { it > 0 }) { "$tag has no white point." }
    return DoubleArray(9) { matrix[it] * D50[it / 3] / whites[it / 3] }
}

/**
 * The diagonal of a CameraCalibration tag. Anything beside the diagonal would mix channels, which
 * doesn't cancel out of the balanced colour. As the specification asks, a calibration made for
 * another profile is ignored.
 */
private fun Tiff.Directory.cameraResponse(tag: Tag): DoubleArray {
    val calibration = numbers(tag, 9)
        ?.takeIf { text(Tag.CameraCalibrationSignature) == text(Tag.ProfileCalibrationSignature) }
        ?: return doubleArrayOf(1.0, 1.0, 1.0)
    require(calibration.indices.all { it % 4 == 0 || calibration[it] == 0.0 }) {
        "The DNG needs a $tag that mixes channels, which isn't supported."
    }
    return positive(tag, DoubleArray(3) { calibration[it * 4] })
}

private fun Tiff.Directory.colors(tag: Tag, count: Int): DoubleArray =
    requireNotNull(numbers(tag, count)) { "The DNG has no $tag, which its colour depends on." }

private fun positive(tag: Tag, values: DoubleArray): DoubleArray {
    require(values.all { it > 0 }) { "$tag is out of range." }
    return values
}

private fun mix(from: DoubleArray, to: DoubleArray, position: Double) =
    DoubleArray(from.size) { from[it] * (1 - position) + to[it] * position }

/** The vector that [matrix] turns into [result]. */
private fun solve(matrix: DoubleArray, result: DoubleArray): DoubleArray {
    val determinant = determinant(matrix)
    val largest = (0..2).fold(1.0) { product, row ->
        product * hypot(hypot(matrix[row * 3], matrix[row * 3 + 1]), matrix[row * 3 + 2])
    }
    require(abs(determinant) > largest * MIN_INDEPENDENCE) { "The DNG's colour matrices can't be inverted." }
    return DoubleArray(3) { column ->
        determinant(DoubleArray(9) { if (it % 3 == column) result[it / 3] else matrix[it] }) / determinant
    }
}

private fun determinant(m: DoubleArray) =
    m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])

private fun DoubleArray.toFloats() = FloatArray(size) { this[it].toFloat() }
