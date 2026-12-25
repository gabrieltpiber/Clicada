package com.camapp.probe.render

private const val RED = 0
private const val GREEN = 1
private const val BLUE = 2

/**
 * Bilinear interpolation of a Bayer mosaic, holding three rows at a time.
 *
 * [pattern] lists the RGB index of each site of the 2x2 cell, from the mosaic's top left corner.
 * Asking for ascending rows reads each row once.
 */
internal class BilinearDemosaic(
    val width: Int,
    val height: Int,
    private val pattern: IntArray,
    private val readRow: (Int, FloatArray) -> Unit,
) {
    private val window = Array(3) { FloatArray(width) }
    private val held = IntArray(3) { -1 }

    init {
        require(width >= 2 && height >= 2) { "Mosaic is smaller than a Bayer cell: ${width}x$height" }
        val diagonal = when (GREEN) {
            pattern[0] -> intArrayOf(pattern[1], pattern[2]).takeIf { pattern[3] == GREEN }
            pattern[1] -> intArrayOf(pattern[0], pattern[3]).takeIf { pattern[2] == GREEN }
            else -> null
        }
        require(diagonal != null && diagonal.sorted() == listOf(RED, BLUE)) {
            "Not a Bayer pattern: ${pattern.joinToString()}"
        }
    }

    /** Fills one row of colour starting at mosaic column [left], as many pixels as [red] holds. */
    fun row(y: Int, left: Int, red: FloatArray, green: FloatArray, blue: FloatArray) {
        for (needed in maxOf(y - 1, 0)..minOf(y + 1, height - 1)) load(needed)
        // Reflecting about the border keeps the parity, and so the colour, of the missing neighbour.
        val above = window[(if (y == 0) 1 else y - 1) % 3]
        val here = window[y % 3]
        val below = window[(if (y == height - 1) y - 1 else y + 1) % 3]

        val cell = (y and 1) * 2
        val redRow = pattern[cell] == RED || pattern[cell + 1] == RED
        val along = if (redRow) red else blue
        val across = if (redRow) blue else red
        var greenSite = pattern[cell + (left and 1)] == GREEN
        for (i in red.indices) {
            val x = left + i
            val west = if (x == 0) 1 else x - 1
            val east = if (x == width - 1) x - 1 else x + 1
            if (greenSite) {
                green[i] = here[x]
                along[i] = (here[west] + here[east]) * 0.5f
                across[i] = (above[x] + below[x]) * 0.5f
            } else {
                along[i] = here[x]
                green[i] = (here[west] + here[east] + above[x] + below[x]) * 0.25f
                across[i] = (above[west] + above[east] + below[west] + below[east]) * 0.25f
            }
            greenSite = !greenSite
        }
    }

    private fun load(y: Int) {
        val slot = y % 3
        if (held[slot] == y) return
        readRow(y, window[slot])
        held[slot] = y
    }
}
