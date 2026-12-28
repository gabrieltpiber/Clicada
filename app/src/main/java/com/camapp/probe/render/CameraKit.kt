package com.camapp.probe.render

/**
 * A camera body, named after the film it takes. That only decides how coarse the grain is if there is any, and the
 * [Aspect] decides the shape of the picture. The engine goes by the order, so new ones go at the end and none ever
 * moves.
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

/** The shape that a picture is cut to. All but [Square] turn with the photo. The engine goes by the order here too. */
internal enum class Aspect(val label: String) {
    /** That of the photo itself, so nothing is cut off. */
    Full("Full"),
    ThreeTwo("3:2"),
    FourFive("4:5"),
    Square("1:1"),
    Wide("16:9");

    /** The one that a tap in the finder changes this to. They go round. */
    val next: Aspect get() = entries[(ordinal + 1) % entries.size]

    /**
     * Width to height of the pictures, upright. [landscape] is whether the photo itself is at least as wide as high.
     * [sensorAspect] is the shape of the whole photo, which only [Full] goes by: its sides to one another, in either
     * order, as [landscape] tells how it is held. engine/src/kit.rs has the same.
     */
    fun ratio(landscape: Boolean, sensorAspect: Float = CameraKit.SENSOR_ASPECT): Float {
        val long = when (this) {
            Full -> maxOf(sensorAspect, 1 / sensorAspect)
            ThreeTwo -> 3f / 2
            FourFive -> 5f / 4
            Square -> 1f
            Wide -> 16f / 9
        }
        return if (landscape) long else 1 / long
    }
}

/** The long side of a photo to its short one, for [Aspect.ratio]. It is never less than 1, however the photo is held. */
internal fun sensorAspectOf(width: Int, height: Int): Float = maxOf(width, height).toFloat() / minOf(width, height)

/**
 * The camera that a photo is to look taken with. The scan is the largest frame of the [aspect] in the middle of the
 * photo, zoomed in by [focalMm] / 35. The negative keeps everything around it.
 *
 * Fails with an IllegalArgumentException if [focalMm] isn't one of [FOCALS].
 */
internal data class CameraKit(
    val body: FilmBody = FilmBody.FullFrame,
    val optic: Optic = Optic.Standard,
    val focalMm: Int = WIDEST,
    val aspect: Aspect = Aspect.Full,
) {
    init {
        require(focalMm in FOCALS) { "No lens has a focal length of $focalMm mm." }
    }

    /** Width to height of the pictures, upright. See [Aspect.ratio]. */
    fun frameAspect(landscape: Boolean, sensorAspect: Float = SENSOR_ASPECT): Float = aspect.ratio(landscape, sensorAspect)

    companion object {
        /** The focal length that takes in as much of the photo as the [aspect] allows. */
        const val WIDEST = 35

        /** The usual shape of a phone's sensor, for as long as nobody knows the real one. */
        const val SENSOR_ASPECT = 4f / 3

        val FOCALS = listOf(WIDEST, 50, 70)
    }
}
