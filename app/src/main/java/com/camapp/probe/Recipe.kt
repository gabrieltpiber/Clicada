package com.camapp.probe

import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.CameraKit
import com.camapp.probe.render.FilmBody
import com.camapp.probe.render.Look
import com.camapp.probe.render.Optic

/**
 * What photos start with until the user picks something else in [NewPhotoLook], and what a photo gets if
 * its own recipe can't be known.
 */
internal val factoryLook = Look.Daylight

/**
 * What to make of a negative. Only film can have [grain] or [adjustments], so use [of] where the look
 * may not be one, or [revised] to change a recipe.
 */
internal data class Recipe(
    val look: Look = factoryLook,
    val grain: Boolean = false,
    val adjustments: Adjustments = Adjustments(),
    /** The camera that the photo is to look taken with, or null for all that the phone's own camera saw. */
    val kit: CameraKit? = null,
) {
    val film get() = look.film
    val adjusted get() = adjustments != Adjustments()

    val label: String
        get() {
            val extras = listOfNotNull("grain".takeIf { grain }, "adjustments".takeIf { adjusted })
            return if (extras.isEmpty()) look.label else "${look.label} with ${extras.joinToString(" and ")}"
        }

    /** What to fall back on if this one fails. It asks less of the photo and of the phone. */
    val simpler: Recipe?
        get() = when {
            grain -> copy(grain = false)
            film -> neutral
            else -> null
        }

    /** The plain scan to compare this with. It has the same [kit], so that both show the same part of the photo. */
    val neutral: Recipe get() = revised(look = Look.Neutral)

    init {
        require(film || !grain && !adjusted) { "A neutral render has no grain and no adjustments." }
    }

    /** This with another look, grain or adjustments, as far as the look can have them. The [kit] stays. */
    fun revised(look: Look = this.look, grain: Boolean = this.grain, adjustments: Adjustments = this.adjustments) =
        of(look, grain, adjustments, kit)

    /**
     * One field per line, for [parse]. Looks go by their name, so renaming one forgets it. Without a [kit] there is
     * nothing about it: the text is what earlier versions wrote then, and scans are found by it.
     */
    fun format() = """
        look=${look.name}
        grain=$grain
        stops=${adjustments.stops}
        kelvin=${adjustments.kelvin}
        glow=${adjustments.glow}
        lift=${adjustments.lift}
    """.trimIndent() + kit?.let { "\n" + it.format() }.orEmpty()

    companion object {
        /** [look] and [kit], with [grain] and [adjustments] if the look can have any. */
        fun of(look: Look, grain: Boolean, adjustments: Adjustments = Adjustments(), kit: CameraKit? = null) =
            if (look.film) Recipe(look, grain, adjustments, kit) else Recipe(look, kit = kit)

        /** Reads what [format] wrote, or returns null if it makes no sense. A missing field has its default. */
        fun parse(text: String): Recipe? {
            val fields = fieldsOf(text)
            val untouched = Adjustments()
            return try {
                of(
                    Look.valueOf(fields["look"].orEmpty()),
                    fields["grain"]?.toBooleanStrict() ?: false,
                    Adjustments(
                        stops = fields["stops"]?.toFloat() ?: untouched.stops,
                        kelvin = fields["kelvin"]?.toInt() ?: untouched.kelvin,
                        glow = fields["glow"]?.toFloat() ?: untouched.glow,
                        lift = fields["lift"]?.toFloat() ?: untouched.lift,
                    ),
                    kitIn(fields),
                )
            } catch (_: IllegalArgumentException) { // An unknown name, not a number or switch, or out of range.
                null
            }
        }
    }
}

/** One field per line, for [parseKit], and the last lines of a [Recipe] that has one. */
internal fun CameraKit.format() = "body=${body.name}\noptic=${optic.name}\nfocal=$focalMm"

/** Reads what [format] wrote, or returns null if it makes no sense. A missing field has its default. */
internal fun parseKit(text: String): CameraKit? = try {
    kitIn(fieldsOf(text))
} catch (_: IllegalArgumentException) {
    null
}

private fun fieldsOf(text: String): Map<String, String> =
    text.lines().associate { it.substringBefore('=') to it.substringAfter('=') }

/** Null if none of the [fields] is about a kit. Throws an IllegalArgumentException if one makes no sense. */
private fun kitIn(fields: Map<String, String>): CameraKit? {
    if (listOf("body", "optic", "focal").none { it in fields }) return null
    val usual = CameraKit()
    return CameraKit(
        body = fields["body"]?.let { FilmBody.valueOf(it) } ?: usual.body,
        optic = fields["optic"]?.let { Optic.valueOf(it) } ?: usual.optic,
        focalMm = fields["focal"]?.toInt() ?: usual.focalMm,
    )
}
