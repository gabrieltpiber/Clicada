package com.camapp.probe.render

/**
 * A camera body, named after the film it takes. That decides the shape of its pictures, and how coarse the grain is
 * if there is any. The engine goes by the order, so new ones go at the end and none ever moves.
 */
internal enum class FilmBody(val label: String) {
    Super16("Super 16"),
    HalfFrame("Half Frame"),
    FullFrame("35 mm"),
    MediumFormat("Medium Format"),
}

/** How a lens draws. The engine goes by the order here too. */
internal enum class Optic(val label: String) {
    /** Leaves the light as the phone saw it. */
    Standard("Standard"),
    /** Lays a veil around anything bright. */
    SoftFocus("Soft Focus"),
    /** Darker and warmer towards the corners. */
    VintageCompact("Vintage Compact"),
    /** Sharp in the middle alone, and dark in the corners. */
    PlasticGlass("Plastic Glass"),
}

/**
 * The camera that a photo is to look taken with. The scan is the largest frame of the [body] in the middle of the
 * photo, zoomed in by [focalMm] / 35. The negative keeps everything around it.
 *
 * Fails with an IllegalArgumentException if [focalMm] isn't one of [FOCALS].
 */
internal data class CameraKit(
    val body: FilmBody = FilmBody.FullFrame,
    val optic: Optic = Optic.Standard,
    val focalMm: Int = WIDEST,
) {
    init {
        require(focalMm in FOCALS) { "No lens has a focal length of $focalMm mm." }
    }

    /**
     * Width to height of the pictures, upright. [landscape] is whether the photo itself is at least as wide as high,
     * which only [FilmBody.FullFrame] goes by. engine/src/kit.rs has the same.
     */
    fun frameAspect(landscape: Boolean): Float = when (body) {
        FilmBody.Super16 -> 5f / 3f
        FilmBody.HalfFrame -> 3f / 4f
        FilmBody.FullFrame -> if (landscape) 3f / 2f else 2f / 3f
        FilmBody.MediumFormat -> 1f
    }

    companion object {
        /** The focal length that takes in as much of the photo as the format allows. */
        const val WIDEST = 35

        val FOCALS = listOf(WIDEST, 50, 70)
    }
}
