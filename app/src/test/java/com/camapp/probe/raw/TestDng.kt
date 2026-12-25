package com.camapp.probe.raw

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** A TIFF field as stored: [count] can be made to disagree with [value]. */
internal class Field(val type: Int, val count: Int, val value: ByteArray)

/**
 * Writes an 8x6 RGGB negative whose fields a test can change or remove by tag number.
 *
 * Each strip holds two rows. Strips are stored last to first, so readers must follow the offsets.
 */
internal class TestDng(private val order: ByteOrder = ByteOrder.LITTLE_ENDIAN) {
    /** Fields describing the shot, always in the first directory. */
    val shot = mutableMapOf(
        274 to shorts(6), // Orientation
        50706 to bytes(1, 4, 0, 0), // DNGVersion
        50728 to rationals(1 to 2, 1 to 1, 5 to 8), // AsShotNeutral
        50964 to signedRationals( // ForwardMatrix1
            446 to 1024, 394 to 1024, 146 to 1024,
            227 to 1024, 734 to 1024, 62 to 1024,
            -14 to 1024, 99 to 1024, 731 to 1024,
        ),
    )

    /** Fields describing the mosaic. */
    val mosaic = mutableMapOf(
        254 to longs(0), // NewSubfileType
        256 to longs(WIDTH), // ImageWidth
        257 to longs(HEIGHT), // ImageLength
        258 to shorts(16), // BitsPerSample
        259 to shorts(1), // Compression
        262 to shorts(32803), // PhotometricInterpretation: colour filter array
        273 to longs(PIXELS_AT + 64, PIXELS_AT + 32, PIXELS_AT), // StripOffsets
        277 to shorts(1), // SamplesPerPixel
        278 to longs(2), // RowsPerStrip
        279 to longs(32, 32, 32), // StripByteCounts
        33421 to shorts(2, 2), // CFARepeatPatternDim
        33422 to bytes(0, 1, 1, 2), // CFAPattern
        50717 to longs(1000), // WhiteLevel
    )

    /** Encodes one directory, or with [preview] a JPEG preview that points to the mosaic. */
    fun encode(preview: Boolean = false, sample: (x: Int, y: Int) -> Int = { _, _ -> 0 }): ByteArray {
        val file = ByteBuffer.allocate(PIXELS_AT + WIDTH * HEIGHT * 2).order(order)
        file.put((if (order == ByteOrder.LITTLE_ENDIAN) "II" else "MM").toByteArray())
        file.putShort(42).putInt(8)
        if (preview) {
            val jpeg = mapOf(
                254 to longs(1), 256 to longs(2), 257 to longs(2), 259 to shorts(7), 262 to shorts(6),
                330 to longs(MOSAIC_DIRECTORY_AT),
            )
            file.directory(jpeg + shot)
            file.position(MOSAIC_DIRECTORY_AT)
            file.directory(mosaic)
        } else {
            file.directory(shot + mosaic)
        }
        for (y in 0 until HEIGHT) for (x in 0 until WIDTH) {
            val strip = HEIGHT / 2 - 1 - y / 2
            file.putShort(PIXELS_AT + strip * 32 + (y % 2) * 16 + x * 2, sample(x, y).toShort())
        }
        return file.array()
    }

    fun bytes(vararg values: Int) = Field(1, values.size, ByteArray(values.size) { values[it].toByte() })

    fun shorts(vararg values: Int) =
        Field(3, values.size, pack(values.size * 2) { values.forEach { putShort(it.toShort()) } })

    fun longs(vararg values: Int) =
        Field(4, values.size, pack(values.size * 4) { values.forEach { putInt(it) } })

    fun signedLongs(vararg values: Int) = Field(9, values.size, longs(*values).value)

    fun rationals(vararg values: Pair<Int, Int>) = Field(5, values.size, fractions(values))

    fun signedRationals(vararg values: Pair<Int, Int>) = Field(10, values.size, fractions(values))

    /** Signed rationals to six decimal places. */
    fun decimals(vararg values: Double) =
        signedRationals(*Array(values.size) { (values[it] * 1_000_000).roundToInt() to 1_000_000 })

    private fun fractions(values: Array<out Pair<Int, Int>>) =
        pack(values.size * 8) { values.forEach { (top, bottom) -> putInt(top).putInt(bottom) } }

    private fun pack(size: Int, write: ByteBuffer.() -> Unit) =
        ByteBuffer.allocate(size).order(order).apply(write).array()

    private fun ByteBuffer.directory(fields: Map<Int, Field>) {
        putShort(fields.size.toShort())
        var overflow = position() + fields.size * 12 + 4
        for ((tag, field) in fields.toSortedMap()) {
            putShort(tag.toShort()).putShort(field.type.toShort()).putInt(field.count)
            if (field.value.size <= 4) {
                put(field.value.copyOf(4))
            } else {
                putInt(overflow)
                field.value.copyInto(array(), overflow)
                overflow += field.value.size
            }
        }
        putInt(0)
    }

    companion object {
        const val WIDTH = 8
        const val HEIGHT = 6
        const val PIXELS_AT = 8192
        private const val MOSAIC_DIRECTORY_AT = 1024
    }
}

/** An opcode list, which is big-endian whatever the byte order of the file. */
internal fun opcodeList(vararg opcodes: ByteArray): Field {
    val list = bigEndian {
        writeInt(opcodes.size)
        opcodes.forEach { write(it) }
    }
    return Field(7, list.size, list)
}

internal fun opcode(id: Int, optional: Boolean, data: ByteArray = ByteArray(0)) = bigEndian {
    writeInt(id)
    writeInt(0x01030000)
    writeInt(if (optional) 1 else 0)
    writeInt(data.size)
    write(data)
}

/** A gain map evenly spaced from edge to edge, flagged optional as Camera2 does. */
internal fun gainMap(
    top: Int, left: Int, bottom: Int, right: Int, pitch: Int,
    rows: Int, columns: Int, vararg gains: Float,
) = opcode(9, optional = true, data = bigEndian {
    for (value in intArrayOf(top, left, bottom, right, 0, 1, pitch, pitch, rows, columns)) writeInt(value)
    writeDouble(1.0 / maxOf(rows - 1, 1))
    writeDouble(1.0 / maxOf(columns - 1, 1))
    writeDouble(0.0)
    writeDouble(0.0)
    writeInt(1)
    gains.forEach { writeFloat(it) }
})

private fun bigEndian(write: DataOutputStream.() -> Unit): ByteArray =
    ByteArrayOutputStream().also { DataOutputStream(it).write() }.toByteArray()
