package com.camapp.probe.render

/** What a negative is developed into. */
internal enum class Look(
    /** The place of the look in `Look::ALL` of engine/src/film/look.rs, counted from 1, or 0 for [Neutral]. */
    val id: Int,
    /**
     * The colour temperature of the light that the film is balanced for on its own, or null if it isn't
     * film. EngineContractTest compares it with the engine's own.
     */
    val kelvin: Int?,
    label: String? = null,
    /** Whether photos can still get this look. Those that were saved with it develop in it either way. */
    val offered: Boolean = true,
) {
    /** A plain scan in the camera's own white balance. */
    Neutral(0, kelvin = null),
    Tungsten(1, kelvin = 3200),
    Midnight(2, kelvin = 3200),
    Silver(3, kelvin = 3200),
    /** Goes by the name it had at first, as saved recipes have that name in them. */
    NightCity(4, kelvin = 4000, "Cyberpunk"),
    Daylight(5, kelvin = 5500),
    Ochre(6, kelvin = 5500),
    ThreeStrip(7, kelvin = 5500, "Three-Strip"),
    Portrait(8, kelvin = 5500),
    BleachBypass(9, kelvin = 5500, "Bleach Bypass"),
    Lagoon(10, kelvin = 5000),
    Instant(11, kelvin = 5500),
    Super16(12, kelvin = 5000, "Super 16"),
    BlackSun(13, kelvin = 5500, "Black Sun", offered = false),
    Ortho(14, kelvin = 5500),
    Overcast(15, kelvin = 5500),
    Afternoon(16, kelvin = 5500),
    Matinee(17, kelvin = 5500),
    TwoStrip(18, kelvin = 5500, "Two-Strip"),
    CrossProcess(19, kelvin = 5500, "Cross Process"),
    Chrome(20, kelvin = 5500),
    Redscale(21, kelvin = 5500),
    Pastel(22, kelvin = 5500),
    Velvet(23, kelvin = 5000),
    Expired(24, kelvin = 5500);

    /** What people get to read, also in the file names of JPEGs. */
    val label: String = label ?: name

    /** Whether this is a film. Only film has crystals, so [Neutral] can't have grain. */
    val film: Boolean get() = kelvin != null
}
