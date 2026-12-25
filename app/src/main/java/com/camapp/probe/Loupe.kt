package com.camapp.probe

import com.camapp.probe.render.Region

/**
 * How closely an open photo is looked at. [side] is the length in pixels of the square that is shown,
 * or null for the whole photo. The names are on screen, and Android saves them.
 */
internal enum class InspectionMode(val side: Int?) {
    Frame(null),
    Detail(512),
    Grain(256),
}

internal enum class Direction(val dx: Int, val dy: Int) {
    Up(0, -1),
    Down(0, 1),
    Left(-1, 0),
    Right(1, 0),
}

/**
 * The pixel of an upright scan to look at in [mode], counted from the top left corner. It means the same
 * after a restart, whatever the size of the screen.
 */
internal data class LoupeTarget(val mode: InspectionMode, val x: Int, val y: Int) {
    init {
        require(mode != InspectionMode.Frame) { "The whole frame has no target." }
        require(x >= 0 && y >= 0) { "The target $x, $y is outside of any photo." }
    }

    fun format() = "${mode.name}@$x,$y"

    companion object {
        private val pattern = Regex("(Detail|Grain)@(0|[1-9][0-9]{0,9}),(0|[1-9][0-9]{0,9})")

        /** Reads exactly what [format] writes, or returns null. */
        fun parse(text: String): LoupeTarget? = pattern.matchEntire(text)?.let {
            val (mode, x, y) = it.destructured
            // Ten digits can still be too many for an Int.
            LoupeTarget(InspectionMode.valueOf(mode), x.toIntOrNull() ?: return null, y.toIntOrNull() ?: return null)
        }
    }
}

/** The edges of a region as fractions of the scan, from 0 to 1. */
internal data class Marker(val left: Float, val top: Float, val right: Float, val bottom: Float)

/**
 * A [target] on an upright scan of [scanWidth] x [scanHeight]. It can be anywhere, even in a corner: the
 * [region] around it is moved, and if need be cut, to stay inside the scan. So changing the mode and
 * going back shows the same region again.
 */
internal data class Loupe(val target: LoupeTarget, val scanWidth: Int, val scanHeight: Int) {
    val mode: InspectionMode get() = target.mode

    val region: Region = run {
        val side = checkNotNull(mode.side)
        val width = minOf(side, scanWidth)
        val height = minOf(side, scanHeight)
        Region(
            left = (target.x - width / 2).coerceIn(0, scanWidth - width),
            top = (target.y - height / 2).coerceIn(0, scanHeight - height),
            width,
            height,
        )
    }

    val marker: Marker
        get() = with(region) {
            Marker(
                left.toFloat() / scanWidth,
                top.toFloat() / scanHeight,
                (left + width).toFloat() / scanWidth,
                (top + height).toFloat() / scanHeight,
            )
        }

    /** Moves by half a region, or less where the scan ends. */
    fun step(direction: Direction): Loupe = copy(
        target = target.copy(
            x = if (direction.dx == 0) target.x else stepped(region.left, region.width, scanWidth, direction.dx),
            y = if (direction.dy == 0) target.y else stepped(region.top, region.height, scanHeight, direction.dy),
        ),
    )

    fun canStep(direction: Direction): Boolean = step(direction).region != region

    /** Moves to a point on an overview of the scan, given from 0 to 1 across and down. */
    fun at(fx: Float, fy: Float): Loupe = copy(target = target.copy(x = pixel(fx, scanWidth), y = pixel(fy, scanHeight)))

    companion object {
        fun at(mode: InspectionMode, scanWidth: Int, scanHeight: Int, fx: Float = .5f, fy: Float = .5f) =
            Loupe(LoupeTarget(mode, 0, 0), scanWidth, scanHeight).at(fx, fy)
    }
}

/** Where the middle of a region ends up that is [extent] of [length] pixels long and starts at [start]. */
private fun stepped(start: Int, extent: Int, length: Int, sign: Int): Int {
    val step = (extent / 2).coerceAtLeast(1)
    return (start + sign * step).coerceIn(0, length - extent) + extent / 2
}

private fun pixel(fraction: Float, length: Int) = (fraction.coerceIn(0f, 1f) * length).toInt().coerceAtMost(length - 1)
