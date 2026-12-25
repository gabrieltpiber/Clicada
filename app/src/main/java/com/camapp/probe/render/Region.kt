package com.camapp.probe.render

/**
 * A rectangle of pixels in an upright scan, counted from its top left corner. It can lie outside a given
 * scan, which then refuses it.
 *
 * Fails with an IllegalArgumentException if it is empty or starts before the corner.
 */
internal data class Region(val left: Int, val top: Int, val width: Int, val height: Int) {
    init {
        require(left >= 0 && top >= 0) { "The region starts at $left, $top, outside of any photo." }
        require(width > 0 && height > 0) { "The region is ${width}x$height, which is empty." }
    }

    /** Fails with an IllegalArgumentException unless all of it lies in a scan of [scanWidth] x [scanHeight]. */
    fun requireFits(scanWidth: Int, scanHeight: Int) {
        // Neither subtraction can overflow, unlike left + width.
        require(left <= scanWidth - width && top <= scanHeight - height) {
            "The region of ${width}x$height at $left, $top leaves the photo, which is ${scanWidth}x$scanHeight."
        }
    }
}
