package com.camapp.probe.render

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.SortedMap
import kotlin.math.roundToInt

/** A flat chart colour in linear sRGB. */
internal enum class Patch(val red: Double, val green: Double, val blue: Double) {
    Red(0.6, 0.1, 0.1),
    Green(0.1, 0.6, 0.1),
    Blue(0.1, 0.1, 0.6),
    Grey(0.2, 0.2, 0.2),
}

/**
 * A synthetic negative laid out like Camera2's DngCreator output: little-endian, one IFD,
 * uncompressed 16-bit RGGB in two-row strips.
 *
 * As stored, before orientation, its default crop shows four equal patches:
 *
 *     Red   Green
 *     Blue  Grey
 *
 * The crop origin is odd on both axes, so taking the Bayer phase from the crop swaps red and blue. A
 * chart can be made larger by odd factors, which keep it so.
 */
internal object ChartDng {
    const val CROP_WIDTH = 80
    const val CROP_HEIGHT = 48

    private const val WIDTH = 104
    private const val HEIGHT = 64
    private const val CROP_LEFT = 13
    private const val CROP_TOP = 7
    private const val ROWS_PER_STRIP = 2
    private const val BLACK = 64
    private const val WHITE = 1023

    private const val DIRECTORY_AT = 8

    /** Where the pixels start unless many strips need a longer directory. Truncation tests count on it. */
    private const val MIN_PIXELS_AT = 2048

    /** Room for the directory without the offset and byte count of each strip. */
    private const val DIRECTORY_ROOM = 1024

    /** The camera's response to white in daylight. The patches are scaled by it, so rendering must undo it. */
    val DAYLIGHT = doubleArrayOf(0.5, 1.0, 0.625)

    /** Its response in much greener light than daylight, which no colour temperature describes. */
    val GREENISH = doubleArrayOf(0.3, 1.0, 0.4)

    /**
     * Encodes the chart after [edit] has changed its TIFF fields, keyed by tag. It is [across] times
     * as wide and [down] times as high as [CROP_WIDTH] and [CROP_HEIGHT] say. It was
     * shot in light to whose white the camera has the response [neutral].
     */
    fun encode(
        orientation: Int,
        across: Int = 1,
        down: Int = 1,
        neutral: DoubleArray = DAYLIGHT,
        edit: MutableMap<Int, Field>.() -> Unit = {},
    ): ByteArray = encode(orientation, across, down, neutral, edit) { x, y ->
        sample(patchAt(x / across, y / down), neutral, x, y)
    }

    /**
     * A lamp in the middle of a night without any other light, instead of the patches. It is a square of
     * [side] pixels and clips the sensor.
     */
    fun encodeLamp(side: Int, across: Int, down: Int): ByteArray {
        val left = (CROP_LEFT * 2 + CROP_WIDTH) * across / 2 - side / 2
        val top = (CROP_TOP * 2 + CROP_HEIGHT) * down / 2 - side / 2
        return encode(orientation = 1, across, down, DAYLIGHT, edit = {}) { x, y ->
            if (x - left in 0 until side && y - top in 0 until side) WHITE else BLACK
        }
    }

    private fun encode(
        orientation: Int,
        across: Int,
        down: Int,
        neutral: DoubleArray,
        edit: MutableMap<Int, Field>.() -> Unit,
        sample: (x: Int, y: Int) -> Int,
    ): ByteArray {
        require(across % 2 == 1 && down % 2 == 1) { "The crop origin would be even" }
        val width = WIDTH * across
        val height = HEIGHT * down
        val pixelsAt = pixelsAt(strips = height / ROWS_PER_STRIP)
        val file = ByteBuffer.allocate(pixelsAt + width * height * 2).order(ByteOrder.LITTLE_ENDIAN)
        file.put("II".toByteArray()).putShort(42).putInt(DIRECTORY_AT)
        file.putDirectory(fields(orientation, across, down, neutral, pixelsAt).apply(edit), pixelsAt)
        file.position(pixelsAt)
        for (y in 0 until height) for (x in 0 until width) {
            file.putShort(sample(x, y).toShort())
        }
        return file.array()
    }

    private fun pixelsAt(strips: Int) = maxOf(MIN_PIXELS_AT, DIRECTORY_ROOM + strips * 2 * Int.SIZE_BYTES)

    /** The patch at a place on the chart before it is made larger. */
    private fun patchAt(x: Int, y: Int): Patch {
        val right = x >= CROP_LEFT + CROP_WIDTH / 2
        return if (y < CROP_TOP + CROP_HEIGHT / 2) {
            if (right) Patch.Green else Patch.Red
        } else {
            if (right) Patch.Grey else Patch.Blue
        }
    }

    private fun sample(patch: Patch, neutral: DoubleArray, x: Int, y: Int): Int {
        val level = when (x % 2 + y % 2) {
            0 -> patch.red * neutral[0]
            1 -> patch.green * neutral[1]
            else -> patch.blue * neutral[2]
        }
        return (BLACK + level * (WHITE - BLACK)).roundToInt()
    }

    private fun fields(
        orientation: Int,
        across: Int,
        down: Int,
        neutral: DoubleArray,
        pixelsAt: Int,
    ): SortedMap<Int, Field> {
        val width = WIDTH * across
        val height = HEIGHT * down
        val strips = height / ROWS_PER_STRIP
        val stripBytes = width * ROWS_PER_STRIP * 2
        return sortedMapOf(
            Tag.NEW_SUBFILE_TYPE to longs(0),
            Tag.IMAGE_WIDTH to longs(width),
            Tag.IMAGE_LENGTH to longs(height),
            Tag.BITS_PER_SAMPLE to shorts(16),
            Tag.COMPRESSION to shorts(1),
            Tag.PHOTOMETRIC_INTERPRETATION to shorts(32803), // Colour filter array.
            Tag.STRIP_OFFSETS to longs(*IntArray(strips) { pixelsAt + it * stripBytes }),
            Tag.ORIENTATION to shorts(orientation),
            Tag.SAMPLES_PER_PIXEL to shorts(1),
            Tag.ROWS_PER_STRIP to longs(ROWS_PER_STRIP),
            Tag.STRIP_BYTE_COUNTS to longs(*IntArray(strips) { stripBytes }),
            Tag.PLANAR_CONFIGURATION to shorts(1),
            Tag.CFA_REPEAT_PATTERN_DIM to shorts(2, 2),
            Tag.CFA_PATTERN to bytes(0, 1, 1, 2),
            Tag.DNG_VERSION to bytes(1, 4, 0, 0),
            Tag.DNG_BACKWARD_VERSION to bytes(1, 1, 0, 0),
            Tag.UNIQUE_CAMERA_MODEL to ascii("Clicada test chart"),
            Tag.CFA_PLANE_COLOR to bytes(0, 1, 2),
            Tag.CFA_LAYOUT to shorts(1),
            Tag.BLACK_LEVEL_REPEAT_DIM to shorts(2, 2),
            Tag.BLACK_LEVEL to rationals(64.0, 64.0, 64.0, 64.0),
            Tag.WHITE_LEVEL to longs(WHITE),
            Tag.DEFAULT_SCALE to rationals(1.0, 1.0),
            Tag.DEFAULT_CROP_ORIGIN to longs(CROP_LEFT * across, CROP_TOP * down),
            Tag.DEFAULT_CROP_SIZE to longs(CROP_WIDTH * across, CROP_HEIGHT * down),
            // XYZ to linear sRGB at D65, each row scaled by the neutral of daylight.
            Tag.COLOR_MATRIX_1 to signedRationals(
                1.6202, -0.7686, -0.2493,
                -0.9693, 1.8760, 0.0416,
                0.0348, -0.1275, 0.6608,
            ),
            Tag.AS_SHOT_NEUTRAL to rationals(*neutral),
            Tag.CALIBRATION_ILLUMINANT_1 to shorts(21), // D65.
            Tag.ACTIVE_AREA to longs(0, 0, height, width),
            // Linear sRGB to XYZ at D50: once balanced, this camera's primaries are sRGB's.
            Tag.FORWARD_MATRIX_1 to signedRationals(
                0.4361, 0.3851, 0.1431,
                0.2225, 0.7169, 0.0606,
                0.0139, 0.0971, 0.7142,
            ),
        )
    }

    /**
     * Writes the entries at the current position, then the values too long to sit inside them. All of it
     * must end by [pixelsAt].
     */
    private fun ByteBuffer.putDirectory(fields: SortedMap<Int, Field>, pixelsAt: Int) {
        putShort(fields.size.toShort())
        var overflowAt = position() + fields.size * 12 + 4
        for ((tag, field) in fields) {
            putShort(tag.toShort()).putShort(field.type.toShort()).putInt(field.count)
            if (field.value.size <= 4) {
                put(field.value.copyOf(4))
            } else {
                putInt(overflowAt)
                field.value.copyInto(array(), overflowAt)
                overflowAt += field.value.size + field.value.size % 2 // Values start at even offsets.
            }
        }
        putInt(0) // No further directory.
        check(overflowAt <= pixelsAt) { "The directory runs into the pixels" }
    }

    private fun bytes(vararg values: Int) = Field(1, values.size, ByteArray(values.size) { values[it].toByte() })

    private fun ascii(text: String) = "$text\u0000".toByteArray().let { Field(2, it.size, it) }

    private fun shorts(vararg values: Int) =
        Field(3, values.size, littleEndian(values.size * 2) { values.forEach { putShort(it.toShort()) } })

    private fun rationals(vararg values: Double) = Field(5, values.size, fractions(values))

    private fun signedRationals(vararg values: Double) = Field(10, values.size, fractions(values))

    private fun fractions(values: DoubleArray) = littleEndian(values.size * 8) {
        values.forEach { putInt((it * 10_000).roundToInt()).putInt(10_000) }
    }
}

/** A TIFF field. [count] is written as given, so a test can make it disagree with [value]. */
internal data class Field(val type: Int, val count: Int, val value: ByteArray)

internal fun longs(vararg values: Int) =
    Field(4, values.size, littleEndian(values.size * 4) { values.forEach { putInt(it) } })

private fun littleEndian(size: Int, write: ByteBuffer.() -> Unit): ByteArray =
    ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(write).array()

internal object Tag {
    const val NEW_SUBFILE_TYPE = 254
    const val IMAGE_WIDTH = 256
    const val IMAGE_LENGTH = 257
    const val BITS_PER_SAMPLE = 258
    const val COMPRESSION = 259
    const val PHOTOMETRIC_INTERPRETATION = 262
    const val STRIP_OFFSETS = 273
    const val ORIENTATION = 274
    const val SAMPLES_PER_PIXEL = 277
    const val ROWS_PER_STRIP = 278
    const val STRIP_BYTE_COUNTS = 279
    const val PLANAR_CONFIGURATION = 284
    const val CFA_REPEAT_PATTERN_DIM = 33421
    const val CFA_PATTERN = 33422
    const val DNG_VERSION = 50706
    const val DNG_BACKWARD_VERSION = 50707
    const val UNIQUE_CAMERA_MODEL = 50708
    const val CFA_PLANE_COLOR = 50710
    const val CFA_LAYOUT = 50711
    const val BLACK_LEVEL_REPEAT_DIM = 50713
    const val BLACK_LEVEL = 50714
    const val WHITE_LEVEL = 50717
    const val DEFAULT_SCALE = 50718
    const val DEFAULT_CROP_ORIGIN = 50719
    const val DEFAULT_CROP_SIZE = 50720
    const val COLOR_MATRIX_1 = 50721
    const val AS_SHOT_NEUTRAL = 50728
    const val CALIBRATION_ILLUMINANT_1 = 50778
    const val ACTIVE_AREA = 50829
    const val FORWARD_MATRIX_1 = 50964
}
