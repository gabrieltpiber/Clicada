package com.camapp.probe

import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.Look

/**
 * What photos start with until the user picks something else in [NewPhotoLook], and what a photo gets if
 * its own recipe can't be known.
 */
internal val factoryLook = Look.Daylight

/**
 * What to make of a negative. Only film can have [grain] or [adjustments], so use [of] where the look
 * may not be one.
 */
internal data class Recipe(
    val look: Look = factoryLook,
    val grain: Boolean = false,
    val adjustments: Adjustments = Adjustments(),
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
            film -> Recipe(Look.Neutral)
            else -> null
        }

    init {
        require(film || !grain && !adjusted) { "A neutral render has no grain and no adjustments." }
    }

    /** One field per line, for [parse]. Looks go by their name, so renaming one forgets it. */
    fun format() = """
        look=${look.name}
        grain=$grain
        stops=${adjustments.stops}
        kelvin=${adjustments.kelvin}
        glow=${adjustments.glow}
        lift=${adjustments.lift}
    """.trimIndent()

    companion object {
        /** [look], with [grain] and [adjustments] if it can have any. */
        fun of(look: Look, grain: Boolean, adjustments: Adjustments = Adjustments()) =
            if (look.film) Recipe(look, grain, adjustments) else Recipe(look)

        /** Reads what [format] wrote, or returns null if it makes no sense. A missing field has its default. */
        fun parse(text: String): Recipe? {
            val fields = text.lines().associate { it.substringBefore('=') to it.substringAfter('=') }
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
                )
            } catch (_: IllegalArgumentException) { // An unknown look, not a number or switch, or out of range.
                null
            }
        }
    }
}
