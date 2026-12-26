package com.camapp.probe.render

/**
 * How a film is exposed and scanned. The defaults leave a [Look] as it is.
 *
 * Fails with an IllegalArgumentException if a number isn't finite or leaves its range.
 */
internal data class Adjustments(
    /** Exposure compensation. It changes the negative, and with it the grain and the glow. */
    val stops: Float = 0f,
    /**
     * The colour temperature of the light in which grey looks grey, or [FILM_BALANCE] or
     * [AS_SHOT_BALANCE]. The higher it is, the warmer the photo.
     */
    val kelvin: Int = FILM_BALANCE,
    /** The strength of the glow around lamps, where 1 is that of the look and 0 is none. */
    val glow: Float = 1f,
    /** Stops by which the scan is brighter. The negative, black and white stay as they are. */
    val lift: Float = 0f,
) {
    init {
        // NaN lies in no range.
        require(stops in STOPS) { "The exposure is $stops stops, which isn't in $STOPS." }
        require(kelvin == FILM_BALANCE || kelvin == AS_SHOT_BALANCE || kelvin in KELVIN) {
            "The balance is $kelvin K, which isn't in $KELVIN."
        }
        require(glow in GLOW) { "The glow is $glow, which isn't in $GLOW." }
        require(lift in LIFT) { "The lift is $lift, which isn't in $LIFT." }
    }

    companion object {
        /** Stands for the balance that the [Look] has of its own. */
        const val FILM_BALANCE = 0

        /**
         * Stands for the white balance that the camera noted in the DNG, tint included. It is a code that
         * the engine and saved recipes share, not a temperature, so never show it as one.
         */
        const val AS_SHOT_BALANCE = 1

        val STOPS = -3f..3f
        val KELVIN = 2000..7500
        val GLOW = 0f..2f
        val LIFT = -2f..2f
    }
}
