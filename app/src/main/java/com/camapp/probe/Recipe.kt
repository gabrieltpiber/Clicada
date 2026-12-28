package com.camapp.probe

import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.Aspect
import com.camapp.probe.render.CameraKit
import com.camapp.probe.render.FilmBody
import com.camapp.probe.render.GrainTexture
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
    /**
     * How its grain is made. It is always the default without any. That stays crystals, as saved recipes that name no
     * texture have those. What grain starts with is up to [grainy].
     */
    val texture: GrainTexture = GrainTexture.Crystals,
) {
    val film get() = look.film
    val adjusted get() = adjustments != Adjustments()

    val label: String
        get() {
            val kind = if (texture == GrainTexture.Clouds) "soft grain" else "grain"
            val extras = listOfNotNull(kind.takeIf { grain }, "adjustments".takeIf { adjusted })
            return if (extras.isEmpty()) look.label else "${look.label} with ${extras.joinToString(" and ")}"
        }

    /** What to fall back on if this one fails. It asks less of the photo and of the phone. */
    val simpler: Recipe?
        get() = when {
            grain -> smooth
            film -> neutral
            else -> null
        }

    /** This without grain. */
    val smooth: Recipe get() = revised(grain = false)

    /**
     * What the queue is to develop a photo with that the user has as this. It has the time for soft clouds, but not for
     * crystals: only the editor ever makes those, and the queue keeps no more than its scan of them. Without that
     * scan, the photo is smooth.
     */
    val queued: Recipe get() = if (texture == GrainTexture.Crystals) smooth else this

    /** This with grain: its own if it has any, or else soft clouds. */
    val grainy: Recipe get() = if (grain) this else revised(grain = true, texture = GrainTexture.Clouds)

    /** The plain scan to compare this with. It has the same [kit], so that both show the same part of the photo. */
    val neutral: Recipe get() = revised(look = Look.Neutral)

    init {
        require(film || !grain && !adjusted) { "A neutral render has no grain and no adjustments." }
        require(grain || texture == GrainTexture.Crystals) { "Only grain has a texture." }
    }

    /** This with another look, grain or adjustments, as far as the look can have them. The [kit] stays. */
    fun revised(
        look: Look = this.look,
        grain: Boolean = this.grain,
        adjustments: Adjustments = this.adjustments,
        texture: GrainTexture = this.texture,
    ) = of(look, grain, adjustments, kit, texture)

    /**
     * One field per line, for [parse]. Looks go by their name, so renaming one forgets it. Without a [kit] there is
     * nothing about it, and nothing about a texture of crystals: the text is what earlier versions wrote then, and
     * scans are found by it. With a kit it never is, see [CameraKit.format].
     */
    fun format() = """
        look=${look.name}
        grain=$grain
        stops=${adjustments.stops}
        kelvin=${adjustments.kelvin}
        glow=${adjustments.glow}
        lift=${adjustments.lift}
    """.trimIndent() + kit?.let { "\n" + it.format() }.orEmpty() +
        if (texture == GrainTexture.Crystals) "" else "\ntexture=${texture.name}"

    companion object {
        /** What a new photo starts with. On any film that includes soft clouds, unless the photo is too small for grain. */
        fun starting(look: Look = factoryLook, kit: CameraKit? = null) = Recipe(look, kit = kit).grainy

        /** [look] and [kit], with [grain] and [adjustments] if the look can have any, and a [texture] if it has grain. */
        fun of(
            look: Look,
            grain: Boolean,
            adjustments: Adjustments = Adjustments(),
            kit: CameraKit? = null,
            texture: GrainTexture = GrainTexture.Crystals,
        ) = when {
            !look.film -> Recipe(look, kit = kit)
            grain -> Recipe(look, grain = true, adjustments, kit, texture)
            else -> Recipe(look, grain = false, adjustments, kit)
        }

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
                    fields["texture"]?.let { GrainTexture.valueOf(it) } ?: GrainTexture.Crystals,
                )
            } catch (_: IllegalArgumentException) { // An unknown name, not a number or switch, or out of range.
                null
            }
        }
    }
}

/**
 * One field per line, for [parseKit], and part of a [Recipe] that has one. The aspect is always there, even if it cuts
 * nothing off. Earlier versions wrote none, as each body had a shape of its own then, so a scan that they made with a
 * kit can be cut in another way than its text says by now. This way no recipe has the same text as such a scan.
 */
internal fun CameraKit.format() = "body=${body.name}\noptic=${optic.name}\nfocal=$focalMm\naspect=${aspect.name}"

/**
 * Reads what [format] wrote, or returns null if it makes no sense. A missing field has its default. So what earlier
 * versions wrote cuts nothing off.
 */
internal fun parseKit(text: String): CameraKit? = try {
    kitIn(fieldsOf(text))
} catch (_: IllegalArgumentException) {
    null
}

private fun fieldsOf(text: String): Map<String, String> =
    text.lines().associate { it.substringBefore('=') to it.substringAfter('=') }

/** Null if none of the [fields] is about a kit. Throws an IllegalArgumentException if one makes no sense. */
private fun kitIn(fields: Map<String, String>): CameraKit? {
    if (listOf("body", "optic", "focal", "aspect").none { it in fields }) return null
    val usual = CameraKit()
    return CameraKit(
        body = fields["body"]?.let { FilmBody.valueOf(it) } ?: usual.body,
        optic = fields["optic"]?.let { Optic.valueOf(it) } ?: usual.optic,
        focalMm = fields["focal"]?.toInt() ?: usual.focalMm,
        aspect = fields["aspect"]?.let { Aspect.valueOf(it) } ?: usual.aspect,
    )
}
