package com.camapp.probe

import com.camapp.probe.render.Look
import org.junit.Assert.assertEquals
import org.junit.Test

class FilmPickerTest {
    /** The sheet of films shows these, with the numbers of their places. */
    @Test fun offersOrthoInPlaceOfBlackSun() {
        val labels = listOf("Tungsten", "Cyberpunk", "Daylight", "Midnight", "Silver", "Neutral", "Ochre",
            "Three-Strip", "Portrait", "Bleach Bypass", "Lagoon", "Instant", "Super 16", "Ortho", "Overcast",
            "Afternoon", "Matinee", "Two-Strip")
        assertEquals(labels, pickerLooks.map { it.label })
        assertEquals(listOf(Look.BlackSun), Look.entries - pickerLooks)
    }
}
