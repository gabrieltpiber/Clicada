package com.camapp.probe.render

/** What a negative is developed into. */
internal enum class Look(
    /** What engine/android/src/film.rs calls the look, so neither side may change one alone. */
    val id: Int,
) {
    /** A plain scan in the camera's own white balance. */
    Neutral(0),
    Tungsten(1),
    Midnight(2),
    Silver(3);

    val label: String get() = name

    /** Whether this is a film. Only film has crystals, so [Neutral] can't have grain. */
    val film: Boolean get() = this != Neutral
}
