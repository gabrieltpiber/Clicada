package com.camapp.probe

import com.camapp.probe.render.Look

/** The first films and the plain scan, and then every other look on [offer][Look.offered]. */
internal val pickerLooks: List<Look> =
    listOf(Look.Tungsten, Look.NightCity, Look.Daylight, Look.Midnight, Look.Silver, Look.Neutral)
        .let { first -> first + (Look.entries.filter { it.offered } - first) }

/** What to expect of a look, in a few words. */
internal val Look.summary: String
    get() = when (this) {
        Look.Tungsten -> "Warm light, red halos around lamps"
        Look.NightCity -> "Indigo shadows, amber lamps, wide glow"
        Look.Daylight -> "Natural colours, soft warm glow"
        Look.Midnight -> "Cool blue glow"
        Look.Silver -> "Black and white"
        Look.Neutral -> "Plain render without film"
        Look.Ochre -> "Golden sand, soft muted skies"
        Look.ThreeStrip -> "Rich, distinct primaries"
        Look.Portrait -> "Gentle highlights, warm skin"
        Look.BleachBypass -> "Muted colour, dense blacks"
        Look.Lagoon -> "Cyan shadows, warm faces"
        Look.Instant -> "Soft warm paper, lifted blacks"
        Look.Super16 -> "Earthy greens and reds, coarse grain"
        Look.BlackSun -> "Hard black and white through an orange filter, dark skies"
        Look.Ortho -> "Black and white, darker reds, lighter blues"
        Look.Overcast -> "Quiet blues and greens, rich shadows"
        Look.Afternoon -> "Amber highlights, deep blacks"
        Look.Matinee -> "Soft cinema greens, gentle highlights"
        Look.TwoStrip -> "Warm faces against jade and turquoise"
        Look.CrossProcess -> "Teal shadows, yellow highlights, loud colour"
        Look.Chrome -> "Slide-like contrast, pure colour, no room for error"
        Look.Redscale -> "Embers in the shadows, amber in the light"
        Look.Pastel -> "Airy coral, mint and powder blue"
        Look.Velvet -> "Deep reds and amber over green shadows"
        Look.Expired -> "Plum shadows, sallow light, swollen grain"
    }

/** The light that a look is at its best in, short enough for its carton. */
internal val Look.cue: String
    get() = when (this) {
        Look.Tungsten -> "Lamplight"
        Look.NightCity -> "Neon nights"
        Look.Daylight -> "Sun and shade"
        Look.Midnight -> "After dark"
        Look.Silver -> "Strong shadows"
        Look.Neutral -> "Any light"
        Look.Ochre -> "Low sun"
        Look.ThreeStrip -> "Bright colour"
        Look.Portrait -> "Window light"
        Look.BleachBypass -> "Overcast"
        Look.Lagoon -> "Waterside"
        Look.Instant -> "Bright days"
        Look.Super16 -> "Grey days"
        Look.BlackSun -> "Hard sun"
        Look.Ortho -> "Soft daylight"
        Look.Overcast -> "Cloudy streets"
        Look.Afternoon -> "Golden hour"
        Look.Matinee -> "Leafy shade"
        Look.TwoStrip -> "Sunlit faces"
        Look.CrossProcess -> "Midday sun"
        Look.Chrome -> "Even sun"
        Look.Redscale -> "Open sun"
        Look.Pastel -> "Pale walls"
        Look.Velvet -> "Dim interiors"
        Look.Expired -> "Hazy days"
    }

/** The same as its [cue], with room for a few more words. */
internal val Look.light: String
    get() = when (this) {
        Look.Tungsten -> "Lamps and shop windows"
        Look.NightCity -> "Neon and city nights"
        Look.Daylight -> "Sun or open shade"
        Look.Midnight -> "Streets after dark"
        Look.Silver -> "Evenings, strong shadows"
        Look.Neutral -> "Any light"
        Look.Ochre -> "Low sun, dry landscapes"
        Look.ThreeStrip -> "Bright, colourful scenes"
        Look.Portrait -> "Soft window light"
        Look.BleachBypass -> "Overcast or hard light"
        Look.Lagoon -> "Shade and waterside"
        Look.Instant -> "Bright, casual daylight"
        Look.Super16 -> "Overcast days outdoors"
        Look.BlackSun -> "Hard sun, open skies"
        Look.Ortho -> "Soft daylight"
        Look.Overcast -> "Cloudy skies, city streets"
        Look.Afternoon -> "Golden hour, long shadows"
        Look.Matinee -> "Leafy shade, hazy sun"
        Look.TwoStrip -> "Sunlit faces, trees and skies"
        Look.CrossProcess -> "Midday sun, bold colours"
        Look.Chrome -> "Even sun, metered with care"
        Look.Redscale -> "Open sun, strong shapes"
        Look.Pastel -> "Pale walls, soft sun"
        Look.Velvet -> "Dim interiors, late afternoons"
        Look.Expired -> "Hazy sun, forgotten places"
    }

/** What a carton says about the colours in it. */
internal val Look.process: String
    get() = when (this) {
        Look.Neutral -> "No film"
        Look.Silver, Look.BlackSun, Look.Ortho -> "B&W"
        else -> "Colour"
    }

/** The colour temperature that a look is made for. Without film, that is whatever the camera recorded. */
internal val Look.balance: String get() = kelvin?.let { "$it K" } ?: "As shot"

/** The number on its carton, from 1 on, or null if it is no longer on offer. */
internal val Look.cartonNumber: Int? get() = (pickerLooks.indexOf(this) + 1).takeIf { it > 0 }
