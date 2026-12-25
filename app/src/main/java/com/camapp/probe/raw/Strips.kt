package com.camapp.probe.raw

import java.io.RandomAccessFile
import java.nio.ByteBuffer

private const val SAMPLE_BYTES = 2
private const val TIFF_HEADER_BYTES = 8

/**
 * The [area] of a [width] x [height] mosaic of uncompressed 16-bit samples stored in strips, all
 * checked to lie inside the file.
 */
internal class Strips(
    private val file: RandomAccessFile,
    tiff: Tiff,
    mosaic: Tiff.Directory,
    width: Int,
    height: Int,
    private val area: ActiveArea,
) {
    private val rowBytes = width * SAMPLE_BYTES

    // The specification lets "one strip" be written as the largest 32-bit number.
    private val rowsPerStrip =
        (mosaic.wholes(Tag.RowsPerStrip, 1)?.single() ?: Long.MAX_VALUE).coerceAtMost(height.toLong()).toInt()
    private val offsets: LongArray
    private val bytes = ByteArray(area.width * SAMPLE_BYTES)
    private val samples = ByteBuffer.wrap(bytes).order(tiff.order).asShortBuffer()

    init {
        require(rowsPerStrip > 0) { "${Tag.RowsPerStrip} is out of range." }
        val count = (height + rowsPerStrip - 1) / rowsPerStrip
        offsets = requireNotNull(mosaic.wholes(Tag.StripOffsets, count)) {
            "The DNG has no ${Tag.StripOffsets}. Tiled DNGs aren't supported."
        }
        val sizes = requireNotNull(mosaic.wholes(Tag.StripByteCounts, count)) {
            "The DNG has no ${Tag.StripByteCounts}."
        }
        for (strip in 0 until count) {
            val needed = minOf(rowsPerStrip, height - strip * rowsPerStrip).toLong() * rowBytes
            require(sizes[strip] >= needed) { "Strip $strip of the DNG is too short for its rows." }
            require(offsets[strip] in TIFF_HEADER_BYTES..tiff.length - needed) {
                "The DNG is incomplete: strip $strip lies outside the file."
            }
        }
    }

    /** Reads row [y] of the area into [row]. The samples are unsigned. */
    fun read(y: Int, row: ShortArray) {
        val stored = area.top + y
        file.seek(offsets[stored / rowsPerStrip] + stored % rowsPerStrip * rowBytes + area.left * SAMPLE_BYTES)
        file.readFully(bytes)
        samples.rewind()
        samples.get(row)
    }
}
