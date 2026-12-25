package com.camapp.probe.render

/** Where a [sourceWidth] x [sourceHeight] frame lands once its EXIF [orientation] is applied. */
internal class Upright(orientation: Int, val sourceWidth: Int, val sourceHeight: Int) {
    private val transposed: Boolean
    private val flipColumns: Boolean
    private val flipRows: Boolean

    init {
        require(orientation in 1..8) { "Invalid EXIF orientation: $orientation" }
        require(sourceWidth > 0 && sourceHeight > 0) { "Empty frame: ${sourceWidth}x$sourceHeight" }
        transposed = orientation >= 5
        flipColumns = orientation == 2 || orientation == 3 || orientation == 7 || orientation == 8
        flipRows = orientation == 3 || orientation == 4 || orientation == 6 || orientation == 7
    }

    val width = if (transposed) sourceHeight else sourceWidth
    val height = if (transposed) sourceWidth else sourceHeight

    /** The upright rectangle covered by [rows] source rows from [firstRow] on. */
    fun band(firstRow: Int, rows: Int): Band {
        val position = if (flipRows) sourceHeight - firstRow - rows else firstRow
        val columnStride = if (transposed) rows else 1
        val rowStride = if (transposed) 1 else sourceWidth
        return Band(
            left = if (transposed) position else 0,
            top = if (transposed) 0 else position,
            width = if (transposed) rows else sourceWidth,
            height = if (transposed) sourceWidth else rows,
            origin = (if (flipColumns) (sourceWidth - 1) * columnStride else 0) +
                (if (flipRows) (rows - 1) * rowStride else 0),
            columnStep = if (flipColumns) -columnStride else columnStride,
            rowStep = if (flipRows) -rowStride else rowStride,
        )
    }
}

/**
 * An upright rectangle, and how source pixels index its packed row-major buffer: source column x
 * of the band's row r belongs at `origin + r * rowStep + x * columnStep`.
 */
internal class Band(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val origin: Int,
    val columnStep: Int,
    val rowStep: Int,
)
