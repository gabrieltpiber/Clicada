package com.camapp.probe.raw

import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Strip tables and gain maps of real negatives are far smaller. */
private const val MAX_VALUE_BYTES = 1 shl 20

private const val ENTRY_BYTES = 12

/** The tags this package reads, named as in the DNG specification so messages can quote them. */
internal enum class Tag(val id: Int) {
    NewSubfileType(254),
    ImageWidth(256),
    ImageLength(257),
    BitsPerSample(258),
    Compression(259),
    PhotometricInterpretation(262),
    StripOffsets(273),
    Orientation(274),
    SamplesPerPixel(277),
    RowsPerStrip(278),
    StripByteCounts(279),
    SubIFDs(330),
    SampleFormat(339),
    CFARepeatPatternDim(33421),
    CFAPattern(33422),
    DNGVersion(50706),
    CFAPlaneColor(50710),
    CFALayout(50711),
    LinearizationTable(50712),
    BlackLevelRepeatDim(50713),
    BlackLevel(50714),
    BlackLevelDeltaH(50715),
    BlackLevelDeltaV(50716),
    WhiteLevel(50717),
    DefaultScale(50718),
    DefaultCropOrigin(50719),
    DefaultCropSize(50720),
    ColorMatrix1(50721),
    ColorMatrix2(50722),
    CameraCalibration1(50723),
    CameraCalibration2(50724),
    AnalogBalance(50727),
    AsShotNeutral(50728),
    BaselineExposure(50730),
    CalibrationIlluminant1(50778),
    CalibrationIlluminant2(50779),
    ActiveArea(50829),
    CameraCalibrationSignature(50931),
    ProfileCalibrationSignature(50932),
    ForwardMatrix1(50964),
    ForwardMatrix2(50965),
    RowInterleaveFactor(50975),
    OpcodeList1(51008),
    OpcodeList2(51009),
    OpcodeList3(51022),
    CalibrationIlluminant3(52529),
    ColorMatrix3(52531),
    ForwardMatrix3(52532),
    ColumnInterleaveFactor(52547),
}

/** Bounds-checked access to a classic TIFF. Nothing is allocated before it is known to fit. */
internal class Tiff(private val file: RandomAccessFile) {
    val length = file.length()
    val order: ByteOrder
    val first: Directory

    init {
        val mark = read(0, 2)
        order = when (mark.getShort().toInt()) {
            0x4949 -> ByteOrder.LITTLE_ENDIAN
            0x4d4d -> ByteOrder.BIG_ENDIAN
            else -> throw IllegalArgumentException("This isn't a DNG file.")
        }
        val header = read(2, 6).order(order)
        require(header.getShort().toInt() == 42) { "This isn't a DNG file." }
        first = directory(header.getInt().toUInt().toLong())
    }

    fun directory(offset: Long): Directory {
        val count = read(offset, 2).order(order).getShort().toInt() and 0xffff
        val table = read(offset + 2, count.toLong() * ENTRY_BYTES).order(order)
        return Directory(List(count) { index ->
            val tag = table.getShort().toInt() and 0xffff
            val type = table.getShort().toInt()
            val values = table.getInt().toUInt().toLong()
            val pointer = table.getInt().toUInt().toLong()
            val inline = offset + 2 + index * ENTRY_BYTES + 8
            tag to Entry(type, values, pointer, inline)
        }.toMap())
    }

    private fun read(offset: Long, size: Long): ByteBuffer {
        require(size <= MAX_VALUE_BYTES) { "The DNG holds an implausibly large tag." }
        require(offset in 0..length - size) { "The DNG is incomplete." }
        val bytes = ByteArray(size.toInt())
        file.seek(offset)
        file.readFully(bytes)
        return ByteBuffer.wrap(bytes)
    }

    class Entry(val type: Int, val count: Long, val pointer: Long, val inline: Long)

    inner class Directory(private val entries: Map<Int, Entry>) {
        operator fun contains(tag: Tag) = tag.id in entries

        /** How many values a tag claims to hold, which is 0 when the tag is absent. */
        fun count(tag: Tag): Long = entries[tag.id]?.count ?: 0

        /** The undecoded value of a byte tag, or null when the tag is absent. */
        fun bytes(tag: Tag): ByteBuffer? = entries[tag.id]?.let {
            require(it.type == 1 || it.type == 7) { "$tag has an unexpected type." }
            value(it, 1)
        }

        /** A text tag without its terminator. The specification reads an absent one as empty. */
        fun text(tag: Tag): String {
            val entry = entries[tag.id] ?: return ""
            require(entry.type == 1 || entry.type == 2) { "$tag has an unexpected type." }
            return String(value(entry, 1).array()).substringBefore('\u0000')
        }

        /** Exactly [count] values of a numeric tag, or null when the tag is absent. */
        fun numbers(tag: Tag, count: Int): DoubleArray? {
            val entry = entries[tag.id] ?: return null
            require(entry.count == count.toLong()) { "$tag has ${entry.count} values instead of $count." }
            val size = when (entry.type) {
                1, 7 -> 1
                3 -> 2
                4, 9, 13 -> 4
                5, 10 -> 8
                else -> throw IllegalArgumentException("$tag has an unexpected type.")
            }
            val data = value(entry, size)
            return DoubleArray(count) {
                when (entry.type) {
                    1, 7 -> (data.get().toInt() and 0xff).toDouble()
                    3 -> (data.getShort().toInt() and 0xffff).toDouble()
                    4, 13 -> data.getInt().toUInt().toDouble()
                    9 -> data.getInt().toDouble()
                    5 -> data.getInt().toUInt().toDouble() / data.getInt().toUInt().toDouble()
                    else -> data.getInt().toDouble() / data.getInt()
                }
            }.also { values -> require(values.all { it.isFinite() }) { "$tag has an undefined value." } }
        }

        /** Like [numbers], for sizes, positions and codes: a fraction or a negative number is refused. */
        fun wholes(tag: Tag, count: Int): LongArray? = numbers(tag, count)?.let { values ->
            require(values.all { it >= 0 && it % 1 == 0.0 }) { "$tag is out of range." }
            LongArray(count) { values[it].toLong() }
        }

        /** The single whole number of a tag that is either present or has a [default]. */
        fun whole(tag: Tag, default: Int? = null): Int {
            val value = wholes(tag, 1)?.single()
                ?: return requireNotNull(default) { "The DNG has no $tag." }
            require(value <= Int.MAX_VALUE) { "$tag is out of range." }
            return value.toInt()
        }

        private fun value(entry: Entry, size: Int): ByteBuffer {
            val bytes = entry.count * size
            return read(if (bytes <= 4) entry.inline else entry.pointer, bytes).order(order)
        }
    }
}
