package com.camapp.probe

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.PathParser
import com.camapp.probe.render.Look
import com.camapp.probe.render.Optic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FilmArtTest {
    private val skin = Color(0xFFE0AC8A)

    private fun Color.parts() = listOf(red, green, blue)

    /** Also those that are no longer on offer, as photos can still have them. */
    @Test fun everyLookHasACartonOfItsOwn() {
        val cartons = Look.entries.map { look -> look.carton.let { it.paper to it.marks.map(Mark::data) } }
        assertEquals(cartons.size, cartons.toSet().size)
        assertTrue(cartons.all { (_, marks) -> marks.isNotEmpty() })
    }

    @Test fun everyShapeOnACartonIsValid() {
        for (mark in Look.entries.flatMap { it.carton.marks }) {
            assertTrue(mark.data, PathParser().parsePathString(mark.data).toNodes().size > 1)
        }
    }

    @Test fun cartonsAreNumberedInTheOrderOfThePicker() {
        assertEquals((1..24).toList(), pickerLooks.map { it.cartonNumber })
        assertNull(Look.BlackSun.cartonNumber)
    }

    @Test fun cartonsSayWhatIsInThem() {
        assertEquals(listOf(Look.Silver, Look.Ortho), pickerLooks.filter { it.process == "B&W" })
        assertEquals(listOf(Look.Neutral), pickerLooks.filter { it.process == "No film" })
        assertEquals("3200 K", Look.Tungsten.balance)
        assertEquals("As shot", Look.Neutral.balance)
    }

    @Test fun samplesHaveTheCharacterOfTheirFilm() {
        assertEquals(skin, Look.Neutral.character.of(skin))
        for (look in Look.entries.filter { it.process == "B&W" }) {
            val (red, green, blue) = look.character.of(skin).parts()
            assertEquals("$look", red, green, 1e-6f)
            assertEquals("$look", green, blue, 1e-6f)
        }
        val (red, _, blue) = Look.Midnight.character.of(Color(0xFF808080)).parts()
        assertTrue(blue > red)
        // Three-Strip sets colours apart, and Bleach Bypass takes them out.
        fun spread(look: Look) = look.character.of(skin).parts().let { it.max() - it.min() }
        assertTrue(spread(Look.ThreeStrip) > spread(Look.Daylight))
        assertTrue(spread(Look.BleachBypass) < spread(Look.Daylight))
        assertTrue(spread(Look.Overcast) < spread(Look.Daylight))
        // Amber where it is bright, and hardly any of it in the dark.
        fun warmth(look: Look, grey: Long) = look.character.of(Color(grey)).let { it.red - it.blue }
        assertTrue(warmth(Look.Afternoon, 0xFFE8E8E8) > warmth(Look.Daylight, 0xFFE8E8E8) + .15f)
        assertTrue(warmth(Look.Afternoon, 0xFF1C1C1C) < warmth(Look.Ochre, 0xFF1C1C1C))
        val (dimRed, dimGreen, dimBlue) = Look.Matinee.character.of(Color(0xFF1C1C1C)).parts()
        assertTrue(dimGreen > dimRed && dimGreen > dimBlue)
    }

    @Test fun twoStripBringsLeavesAndSkiesTogetherAndKeepsGreyAndSkinApart() {
        val film = Look.TwoStrip.character
        val (leaf, sky) = listOf(0xFF3F9A4B, 0xFF2F5FC0).map { Color(it) }
        fun blueOverGreen(color: Color) = color.blue - color.green
        val apart = blueOverGreen(sky) - blueOverGreen(leaf)
        assertTrue(blueOverGreen(film.of(sky)) - blueOverGreen(film.of(leaf)) < .6f * apart)
        for (cool in listOf(leaf, sky).map(film::of)) assertTrue(cool.red < minOf(cool.green, cool.blue))
        val face = film.of(skin)
        assertTrue(face.red > face.green && face.green > face.blue)
        val (red, green, blue) = film.of(Color(0xFF808080)).parts()
        assertEquals(red, green, 1e-6f)
        assertEquals(green, blue, 1e-6f)
    }

    /** Each by what sets it apart in the engine too. */
    @Test fun theLaterFilmsHaveACharacterOfTheirOwn() {
        val (light, grey, dark) = listOf(0xFFE8E8E8, 0xFF808080, 0xFF1C1C1C).map { Color(it) }
        val (red, sky) = listOf(0xFFC8322B, 0xFF2F5FC0).map { Color(it) }
        fun seen(look: Look, color: Color) = look.character.of(color)
        fun spread(color: Color) = color.parts().let { it.max() - it.min() }
        fun sum(color: Color) = color.parts().sum()

        // Teal where it is dark, and yellow where it is bright.
        seen(Look.CrossProcess, dark).let { assertTrue(minOf(it.green, it.blue) > it.red + .06f) }
        seen(Look.CrossProcess, light).let { assertTrue(minOf(it.red, it.green) > it.blue + .25f) }
        // Contrast and colour, with greys that stay grey.
        assertTrue(sum(seen(Look.Chrome, dark)) < .5f * sum(seen(Look.Daylight, dark)))
        assertTrue(spread(seen(Look.Chrome, red)) > spread(seen(Look.Daylight, red)) + .2f)
        for (tone in listOf(light, grey, dark)) assertTrue(spread(seen(Look.Chrome, tone)) < .02f)
        // Nothing is blue any more, not even the sky.
        for (color in listOf(light, grey, dark, red, sky, skin)) {
            seen(Look.Redscale, color).let { assertTrue(it.red > it.green && it.green > it.blue) }
        }
        // Paler and brighter.
        assertTrue(spread(seen(Look.Pastel, red)) < .7f * spread(seen(Look.Daylight, red)))
        assertTrue(sum(seen(Look.Pastel, grey)) > sum(seen(Look.Daylight, grey)) + .15f)
        // Green in the dark, and amber above it.
        seen(Look.Velvet, dark).let { assertTrue(it.green > maxOf(it.red, it.blue) + .03f) }
        seen(Look.Velvet, light).let { assertTrue(it.red > it.green + .1f && it.green > it.blue + .1f) }
        // Plum in the dark, and sallow above it.
        seen(Look.Expired, dark).let { assertTrue(minOf(it.red, it.blue) > it.green + .04f) }
        seen(Look.Expired, light).let { assertTrue(minOf(it.red, it.green) > it.blue + .15f) }
    }

    @Test fun lensesDarkenTheCornersAndLeaveTheMiddle() {
        val falloff = floatArrayOf(.25f, .36f, .52f) // Vintage Compact in engine/src/film/lens.rs.
        assertEquals(Color.White, falloff(falloff, 0f))
        val (red, green, blue) = falloff(falloff, 1f).parts()
        assertTrue(red > green && green > blue && red < .9f)
    }

    @Test fun aStandardLensShowsNothing() {
        assertEquals(OpticMix(), OpticMix.of(Optic.Standard))
        assertEquals(3, Optic.entries.map(OpticMix::of).filter { it != OpticMix() }.toSet().size)
    }
}
