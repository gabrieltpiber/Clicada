package com.camapp.probe.raw

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.roundToInt

/** Reads the colour of negatives whose light is known, because the test computes their neutral. */
class ShotColorTest {
    @get:Rule val folder = TemporaryFolder()

    /** What a camera's maker measured under one light. The two below differ a lot, so any blend shows. */
    private class Profile(
        val source: Int,
        val kelvin: Double,
        val color: DoubleArray,
        val response: DoubleArray,
        val forward: DoubleArray,
    )

    private val tungsten = Profile(
        17, 2850.0, // Standard light A
        color = doubleArrayOf(1.10, -0.45, -0.05, -0.40, 1.25, 0.15, -0.05, 0.20, 0.45),
        response = doubleArrayOf(1.10, 1.0, 0.90),
        forward = doubleArrayOf(0.70, 0.20, 0.06, 0.30, 0.75, -0.05, 0.05, -0.20, 1.00),
    )
    private val daylight = Profile(
        21, 6500.0, // D65
        color = doubleArrayOf(0.85, -0.25, -0.10, -0.45, 1.30, 0.10, -0.10, 0.25, 0.60),
        response = doubleArrayOf(0.95, 1.0, 1.05),
        forward = doubleArrayOf(0.45, 0.40, 0.12, 0.20, 0.90, -0.10, 0.02, 0.05, 0.75),
    )
    private val analogBalance = doubleArrayOf(1.5, 1.0, 1.25)

    /** Published CIE 1931 x and y of lights by correlated colour temperature. D50 lies off the black body curve. */
    private val lights = mapOf(
        3000.0 to (0.4369 to 0.4041),
        4000.0 to (0.3805 to 0.3768),
        5003.0 to (0.3457 to 0.3585),
    )

    @Test fun blendsTwoCalibrationsByInverseColourTemperature() {
        for ((kelvin, light) in lights) {
            val warmth = (1 / kelvin - 1 / daylight.kelvin) / (1 / tungsten.kelvin - 1 / daylight.kelvin)
            val expected = blend(onD50(daylight.forward), onD50(tungsten.forward), warmth)
            for ((first, second) in listOf(tungsten to daylight, daylight to tungsten)) {
                val dng = calibrated(first, second, neutral(light, warmth))
                assertMatrix("$kelvin K", expected, forwardMatrix(dng), 1e-3f)
            }
        }
    }

    @Test fun usesTheClosestCalibrationForLightBeyondBoth() {
        val candle = neutral(0.5267 to 0.4133, 1.0) // 2000 K
        assertMatrix("candle", onD50(tungsten.forward), forwardMatrix(calibrated(tungsten, daylight, candle)), 1e-6f)
        val sky = neutral(0.2807 to 0.2884, 0.0) // 10000 K
        assertMatrix("sky", onD50(daylight.forward), forwardMatrix(calibrated(tungsten, daylight, sky)), 1e-6f)
    }

    @Test fun ignoresACalibrationMadeForAnotherProfile() {
        val (kelvin, light) = lights.entries.first()
        val warmth = (1 / kelvin - 1 / daylight.kelvin) / (1 / tungsten.kelvin - 1 / daylight.kelvin)
        val dng = calibrated(tungsten, daylight, neutral(light, warmth, calibrated = false))
        dng.shot[50931] = Field(2, 6, "maker\u0000".toByteArray()) // CameraCalibrationSignature
        dng.shot[50723] = dng.decimals(*DoubleArray(9) { 1.0 }) // It would mix channels.

        val expected = blend(onD50(daylight.forward), onD50(tungsten.forward), warmth)
        assertMatrix("mismatched", expected, forwardMatrix(dng), 1e-3f)

        dng.shot[50932] = dng.shot.getValue(50931) // ProfileCalibrationSignature
        assertRejected("CameraCalibration1", dng)
    }

    /** A diagonal calibration and the analog balance cancel out of balanced colour. */
    @Test fun keepsTheMatrixOfASingleCalibration() {
        val plain = TestDng()
        val expected = forwardMatrix(plain)
        plain.shot[50778] = plain.shorts(21) // CalibrationIlluminant1
        plain.shot[50721] = plain.decimals(*daylight.color) // ColorMatrix1
        plain.shot[50723] = plain.decimals(*diagonal(daylight.response)) // CameraCalibration1
        plain.shot[50727] = plain.decimals(*analogBalance) // AnalogBalance

        assertArrayEquals(expected, forwardMatrix(plain), 0f)
    }

    @Test fun rejectsProfilesItCannotBlend() {
        fun rejectsProfile(reason: String, edit: TestDng.() -> Unit) = assertRejected(
            reason,
            calibrated(tungsten, daylight, neutral(lights.getValue(4000.0), 0.49)).apply(edit),
        )

        // The first matrix never stands in for a pair that is incomplete.
        rejectsProfile("no CalibrationIlluminant1") { shot.remove(50778) }
        rejectsProfile("no CalibrationIlluminant2") { shot.remove(50779) }
        rejectsProfile("no ColorMatrix1") { shot.remove(50721) }
        rejectsProfile("no ColorMatrix2") { shot.remove(50722) }
        rejectsProfile("no ForwardMatrix1") { shot.remove(50964) }
        rejectsProfile("no ForwardMatrix2") { shot.remove(50965) }

        rejectsProfile("CalibrationIlluminant2 is light source 0") { shot[50779] = shorts(0) } // Unknown
        rejectsProfile("CalibrationIlluminant1 is light source 255") { shot[50778] = shorts(255) } // Custom
        rejectsProfile("same colour temperature") { shot[50779] = shorts(17) }
        rejectsProfile("three lights") { shot[52529] = shorts(23) } // CalibrationIlluminant3
        rejectsProfile("three lights") { shot[52532] = decimals(*daylight.forward) } // ForwardMatrix3

        rejectsProfile("ForwardMatrix2 has no white") { shot[50965] = decimals(*DoubleArray(9)) }
        rejectsProfile("can't be inverted") { shot[50721] = decimals(*DoubleArray(9)) }
        rejectsProfile("can't be inverted") { shot[50722] = decimals(*DoubleArray(9) { 1.0 + it / 3 }) }
        rejectsProfile("visible light") {
            shot[50721] = decimals(*DoubleArray(9) { -tungsten.color[it] })
            shot[50722] = decimals(*DoubleArray(9) { -daylight.color[it] })
        }
        rejectsProfile("CameraCalibration2") { shot[50724] = decimals(*diagonal(doubleArrayOf(1.0, 0.0, 1.0))) }
        rejectsProfile("CameraCalibration2") { shot[50724] = decimals(*DoubleArray(9) { 1.0 }) }
        rejectsProfile("AnalogBalance") { shot[50727] = decimals(1.0, -1.0, 1.0) }
    }

    @Test fun rejectsColourItCannotReproduce() {
        fun rejects(reason: String, edit: TestDng.() -> Unit) = assertRejected(reason, TestDng().apply(edit))

        rejects("AsShotNeutral") { shot.remove(50728) }
        rejects("AsShotNeutral") { shot[50728] = rationals(1 to 2, 0 to 1, 1 to 2) }
        rejects("AsShotNeutral") { shot[50728] = rationals(1 to 2, 0 to 0, 1 to 2) }
        rejects("ForwardMatrix1") { shot.remove(50964) }
        rejects("ForwardMatrix1 has no white") { shot[50964] = decimals(1.0, -1.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0) }
        rejects("CameraCalibration1") {
            shot[50723] = decimals(*DoubleArray(9) { if (it % 4 == 0) 1.0 else 0.1 })
        }
        rejects("CameraCalibration1") { shot[50723] = decimals(*DoubleArray(9)) }
        rejects("CameraCalibration1") { shot[50723] = signedRationals(*Array(9) { it to 0 }) }
        rejects("BaselineExposure") { shot[50730] = signedRationals(17 to 1) }
        rejects("BaselineExposure") { shot[50730] = signedRationals(-17 to 1) }
        rejects("BaselineExposure") { shot[50730] = signedRationals(Int.MAX_VALUE to 1) }
    }

    /** The camera's response to a light, following the specification from x and y to a neutral. */
    private fun neutral(light: Pair<Double, Double>, warmth: Double, calibrated: Boolean = true): DoubleArray {
        val (x, y) = light
        val xyz = doubleArrayOf(x / y, 1.0, (1 - x - y) / y)
        val color = blend(daylight.color, tungsten.color, warmth)
        val response = blend(daylight.response, tungsten.response, warmth)
        val raw = DoubleArray(3) { row ->
            val reference = (0..2).sumOf { color[row * 3 + it] * xyz[it] }
            reference * analogBalance[row] * if (calibrated) response[row] else 1.0
        }
        return DoubleArray(3) { raw[it] / raw.max() }
    }

    private fun calibrated(first: Profile, second: Profile, neutral: DoubleArray) = TestDng().apply {
        shot[50728] = rationals(*Array(3) { (neutral[it] * 1_000_000).roundToInt() to 1_000_000 }) // AsShotNeutral
        shot[50727] = decimals(*analogBalance) // AnalogBalance
        shot[50778] = shorts(first.source) // CalibrationIlluminant1
        shot[50779] = shorts(second.source)
        shot[50721] = decimals(*first.color) // ColorMatrix1
        shot[50722] = decimals(*second.color)
        shot[50723] = decimals(*diagonal(first.response)) // CameraCalibration1
        shot[50724] = decimals(*diagonal(second.response))
        shot[50964] = decimals(*first.forward) // ForwardMatrix1
        shot[50965] = decimals(*second.forward)
    }

    private fun diagonal(values: DoubleArray) = DoubleArray(9) { if (it % 4 == 0) values[it / 4] else 0.0 }

    private fun blend(cool: DoubleArray, warm: DoubleArray, warmth: Double) =
        DoubleArray(cool.size) { cool[it] + (warm[it] - cool[it]) * warmth }

    /** Scales each row to add up to the matching part of D50. */
    private fun onD50(matrix: DoubleArray): DoubleArray {
        val white = doubleArrayOf(0.9642, 1.0, 0.8249)
        return DoubleArray(9) { matrix[it] * white[it / 3] / matrix.slice(it / 3 * 3..it / 3 * 3 + 2).sum() }
    }

    private fun assertMatrix(name: String, expected: DoubleArray, actual: FloatArray, tolerance: Float) =
        assertArrayEquals(name, FloatArray(9) { expected[it].toFloat() }, actual, tolerance)

    private fun assertRejected(reason: String, dng: TestDng) {
        val failure = assertThrows(reason, IllegalArgumentException::class.java) { forwardMatrix(dng) }
        assertTrue("Expected \"$reason\" in: ${failure.message}", reason in failure.message.orEmpty())
    }

    private fun forwardMatrix(dng: TestDng): FloatArray =
        BayerDng.open(folder.newFile().apply { writeBytes(dng.encode()) }).use { it.forwardMatrix }
}
