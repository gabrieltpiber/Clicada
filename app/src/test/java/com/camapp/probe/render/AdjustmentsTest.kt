package com.camapp.probe.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** The engine is only ever asked for numbers that get past these checks. */
class AdjustmentsTest {
    @Test fun acceptsTheEndsOfEveryRange() {
        Adjustments(stops = -3f, kelvin = 2000, glow = 0f, lift = -2f)
        Adjustments(stops = 3f, kelvin = 7500, glow = 2f, lift = 2f)
    }

    /** Only this one code beside the default. The engine and saved recipes know it by its number. */
    @Test fun takesTheBalanceOfTheCamera() {
        assertEquals(1, Adjustments.AS_SHOT_BALANCE)
        assertEquals(1, Adjustments(kelvin = Adjustments.AS_SHOT_BALANCE).kelvin)
    }

    @Test fun leavesTheLookAloneByDefault() {
        assertEquals(Adjustments(stops = 0f, kelvin = 0, glow = 1f, lift = 0f), Adjustments())
    }

    @Test fun refusesNumbersOutOfRange() {
        for (stops in listOf(-3.01f, 3.01f) + NOT_FINITE) assertRefused { Adjustments(stops = stops) }
        for (kelvin in listOf(Int.MIN_VALUE, -1, 2, 1999, 7501, Int.MAX_VALUE)) {
            assertRefused { Adjustments(kelvin = kelvin) }
        }
        for (glow in listOf(-0.01f, 2.01f) + NOT_FINITE) assertRefused { Adjustments(glow = glow) }
        for (lift in listOf(-2.01f, 2.01f) + NOT_FINITE) assertRefused { Adjustments(lift = lift) }
    }

    private fun assertRefused(adjust: () -> Unit) {
        assertThrows(IllegalArgumentException::class.java) { adjust() }
    }

    private companion object {
        val NOT_FINITE = listOf(Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY)
    }
}
