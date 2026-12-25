package com.camapp.probe.raw

import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val OPTIONAL = 1
private const val GAIN_MAP = 9
private const val OPCODE_HEADER_BYTES = 16
private const val GAIN_MAP_HEADER_BYTES = 76

/** Real lists hold a few. Each gain map costs memory and time for every row, so the count is bounded. */
private const val MAX_OPCODES = 64

private val OPCODE_NAMES = listOf(
    "WarpRectilinear", "WarpFisheye", "FixVignetteRadial", "FixBadPixelsConstant", "FixBadPixelsList",
    "TrimBounds", "MapTable", "MapPolynomial", "GainMap", "DeltaPerRow", "DeltaPerColumn",
    "ScalePerRow", "ScalePerColumn", "WarpRectilinear2",
)

private class Opcode(val id: Int, val optional: Boolean, val data: ByteBuffer)

/**
 * The gain maps to apply to the normalized mosaic, in order.
 *
 * Other corrections are skipped when the file marks them optional, as Camera2 does for its lens warp
 * and hot pixels, and fail otherwise. A gain map in another list also fails, since skipping it would
 * leave visible shading.
 */
internal fun Tiff.Directory.gainMaps(width: Int, height: Int): List<GainMap> =
    listOf(Tag.OpcodeList1, Tag.OpcodeList2, Tag.OpcodeList3).flatMap { list ->
        opcodes(list).mapNotNull { opcode ->
            val gain = opcode.id == GAIN_MAP
            if (gain && list == Tag.OpcodeList2) return@mapNotNull GainMap(opcode.data, width, height)
            require(opcode.optional && !gain) {
                val name = OPCODE_NAMES.getOrNull(opcode.id - 1) ?: "correction ${opcode.id}"
                "The DNG needs $name in $list, which isn't supported."
            }
            null
        }
    }

private fun Tiff.Directory.opcodes(list: Tag): List<Opcode> {
    // Opcode lists are big-endian whatever the byte order of the file.
    val data = bytes(list)?.order(ByteOrder.BIG_ENDIAN) ?: return emptyList()
    require(data.remaining() >= Int.SIZE_BYTES) { "$list is damaged." }
    val count = data.getInt()
    require(count in 0..MAX_OPCODES) { "$list holds $count corrections. At most $MAX_OPCODES are supported." }
    return List(count) {
        require(data.remaining() >= OPCODE_HEADER_BYTES) { "$list is damaged." }
        val id = data.getInt()
        data.getInt() // The DNG version that introduced the opcode.
        val flags = data.getInt()
        val size = data.getInt()
        require(size in 0..data.remaining()) { "$list is damaged." }
        val content = data.slice().order(ByteOrder.BIG_ENDIAN)
        content.limit(size)
        data.position(data.position() + size)
        Opcode(id, flags and OPTIONAL != 0, content)
    }
}

/**
 * One GainMap opcode: a coarse grid of gains spread over an active area of [width] x [height], applied
 * to some of its sites.
 */
internal class GainMap(data: ByteBuffer, width: Int, private val height: Int) {
    private val top: Int
    private val bottom: Int
    private val left: Int
    private val rowPitch: Int
    private val columnPitch: Int
    private val rows: GridAxis
    private val columns: GridAxis
    private val gains: FloatArray

    /** For each affected column, the grid column before it and how far it lies towards the next. */
    private val before: IntArray
    private val fraction: FloatArray

    /** The grid interpolated to the current row. The last gain is repeated to close the final cell. */
    private val line: FloatArray

    init {
        require(data.remaining() >= GAIN_MAP_HEADER_BYTES) { "A GainMap is damaged." }
        top = data.getInt()
        left = data.getInt()
        bottom = data.getInt()
        val right = data.getInt()
        val plane = data.getInt()
        val planes = data.getInt()
        rowPitch = data.getInt()
        columnPitch = data.getInt()
        require(
            top in 0 until bottom && left in 0 until right && plane == 0 && planes >= 1 &&
                rowPitch >= 1 && columnPitch >= 1,
        ) { "A GainMap covers an area that isn't supported." }

        val rowCount = data.getInt()
        val columnCount = data.getInt()
        val rowSpacing = data.getDouble()
        val columnSpacing = data.getDouble()
        rows = GridAxis(rowCount, rowSpacing, data.getDouble(), height)
        columns = GridAxis(columnCount, columnSpacing, data.getDouble(), width)
        val gridPlanes = data.getInt()
        require(gridPlanes == 1 && rowCount.toLong() * columnCount * Float.SIZE_BYTES == data.remaining().toLong()) {
            "A GainMap has a grid that isn't supported."
        }
        gains = FloatArray(rowCount * columnCount) { data.getFloat() }
        require(gains.all { it >= 0 && it.isFinite() }) { "A GainMap has a gain that is out of range." }

        val affected = left until minOf(right, width) step columnPitch
        val positions = affected.map { columns.position(it) }
        before = IntArray(positions.size) { positions[it].toInt() }
        fraction = FloatArray(positions.size) { (positions[it] - before[it]).toFloat() }
        line = FloatArray(columnCount + 1)
    }

    /** Multiplies the affected sites of active row [y] in [row], clipping at white. */
    fun apply(y: Int, row: FloatArray) {
        if (y !in top until minOf(bottom, height) || (y - top) % rowPitch != 0) return

        val position = rows.position(y)
        val above = position.toInt()
        val below = minOf(above + 1, rows.points - 1)
        val towards = (position - above).toFloat()
        val count = columns.points
        for (i in 0 until count) {
            line[i] = gains[above * count + i] * (1 - towards) + gains[below * count + i] * towards
        }
        line[count] = line[count - 1]

        var x = left
        for (i in before.indices) {
            val start = line[before[i]]
            val gain = start + (line[before[i] + 1] - start) * fraction[i]
            row[x] = minOf(row[x] * gain, 1f)
            x += columnPitch
        }
    }
}

/** Grid points along one side of the active area, where [spacing] and [origin] are fractions of [extent]. */
private class GridAxis(
    val points: Int,
    private val spacing: Double,
    private val origin: Double,
    private val extent: Int,
) {
    init {
        require(points >= 1 && (points == 1 || spacing > 0 && spacing.isFinite() && origin.isFinite())) {
            "A GainMap has a grid that isn't supported."
        }
    }

    /** Where the centre of [site] falls between grid points. Sites beyond the grid take its edge. */
    fun position(site: Int): Double =
        if (points == 1) 0.0 else (((site + 0.5) / extent - origin) / spacing).coerceIn(0.0, points - 1.0)
}
