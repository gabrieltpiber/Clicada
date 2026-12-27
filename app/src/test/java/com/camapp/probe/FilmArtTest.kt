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
        assertEquals((1..14).toList(), pickerLooks.map { it.cartonNumber })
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
