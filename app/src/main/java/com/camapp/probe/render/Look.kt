package com.camapp.probe.render

/** What a negative is developed into. */
internal enum class Look(
    /** What engine/android/src/film.rs calls the look, so neither side may change one alone. */
    val id: Int,
    /**
     * The colour temperature of the light that the film is balanced for on its own, or null if it isn't
     * film. engine/src/film/look.rs has the same numbers.
     */
    val kelvin: Int?,
    label: String? = null,
) {
    /** A plain scan in the camera's own white balance. */
    Neutral(0, kelvin = null),
    Tungsten(1, kelvin = 3200),
    Midnight(2, kelvin = 3200),
    Silver(3, kelvin = 3200),
    NightCity(4, kelvin = 4000, "Night City"),
    Daylight(5, kelvin = 5500);

    val label: String = label ?: name

    /** Whether this is a film. Only film has crystals, so [Neutral] can't have grain. */
    val film: Boolean get() = kelvin != null
}
