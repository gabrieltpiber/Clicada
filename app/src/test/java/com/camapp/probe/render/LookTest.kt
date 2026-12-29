package com.camapp.probe.render

import org.junit.Assert.assertEquals
import org.junit.Test

class LookTest {
    /**
     * The engine knows looks by their id, and saved recipes by their name. The order of the looks must
     * decide neither. EngineContractTest compares the ids and the balance with the engine's own.
     */
    @Test fun keepsWhatTheEngineAndSavedRecipesKnowItBy() {
        val known = listOf(
            listOf(0, "Neutral", "Neutral", null),
            listOf(1, "Tungsten", "Tungsten", 3200),
            listOf(2, "Midnight", "Midnight", 3200),
            listOf(3, "Silver", "Silver", 3200),
            listOf(4, "NightCity", "Cyberpunk", 4000),
            listOf(5, "Daylight", "Daylight", 5500),
            listOf(6, "Ochre", "Ochre", 5500),
            listOf(7, "ThreeStrip", "Three-Strip", 5500),
            listOf(8, "Portrait", "Portrait", 5500),
            listOf(9, "BleachBypass", "Bleach Bypass", 5500),
            listOf(10, "Lagoon", "Lagoon", 5000),
            listOf(11, "Instant", "Instant", 5500),
            listOf(12, "Super16", "Super 16", 5000),
            listOf(13, "BlackSun", "Black Sun", 5500),
            listOf(14, "Ortho", "Ortho", 5500),
            listOf(15, "Overcast", "Overcast", 5500),
            listOf(16, "Afternoon", "Afternoon", 5500),
            listOf(17, "Matinee", "Matinee", 5500),
            listOf(18, "TwoStrip", "Two-Strip", 5500),
            listOf(19, "CrossProcess", "Cross Process", 5500),
            listOf(20, "Chrome", "Chrome", 5500),
            listOf(21, "Redscale", "Redscale", 5500),
            listOf(22, "Pastel", "Pastel", 5500),
            listOf(23, "Velvet", "Velvet", 5000),
            listOf(24, "Expired", "Expired", 5500),
        )
        assertEquals(known, Look.entries.sortedBy { it.id }.map { listOf(it.id, it.name, it.label, it.kelvin) })
    }
}
