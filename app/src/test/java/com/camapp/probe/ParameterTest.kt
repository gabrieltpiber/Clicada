package com.camapp.probe

import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.Look
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ParameterTest {
    private val untouched = Adjustments()
    private val films = Look.entries.filter { it.film }

    /** Equal to the bit, as -0 would still count as adjusted and be developed again. */
    @Test fun isUntouchedAgainOnceTheSliderIsBackWhereItStarted() {
        for (look in films) for (parameter in Parameter.entries) {
            val rest = parameter.of(untouched, look)
            val step = (parameter.range.endInclusive - parameter.range.start) / parameter.steps
            for (end in listOf(parameter.range.start, parameter.range.endInclusive)) {
                val moved = parameter.set(untouched, parameter.snap(end), look)
                assertNotEquals("$look, $parameter", untouched, moved)
                for (near in listOf(rest - step / 4, rest, rest + step / 4)) {
                    val back = parameter.set(moved, parameter.snap(near), look)
                    assertEquals("$look, $parameter from $end to $near", untouched, back)
                }
            }
        }
    }

    @Test fun leavesTheNextFilmItsOwnBalance() {
        val back = Parameter.Balance.set(Adjustments(kelvin = 5000), 3200f, Look.Tungsten)
        assertEquals(4000f, Parameter.Balance.of(back, Look.NightCity))
        assertEquals(5500f, Parameter.Balance.of(back, Look.Daylight))
        assertEquals(5000f, Parameter.Balance.of(back, Look.Lagoon))
    }

    @Test fun asShotIsNeverShownOrPlacedAsATemperature() {
        val asShot = Adjustments(kelvin = Adjustments.AS_SHOT_BALANCE)
        for (look in films) {
            assertEquals("As shot", Parameter.Balance.reading(asShot, look))
            assertEquals("${look.kelvin} K", Parameter.Balance.reading(untouched, look))
            assertEquals(Parameter.Balance.of(untouched, look), Parameter.Balance.of(asShot, look))
        }
    }

    @Test fun asShotStaysUntilTheBalanceItselfChanges() {
        val asShot = Adjustments(kelvin = Adjustments.AS_SHOT_BALANCE)
        for (look in films) {
            for (other in Parameter.entries - Parameter.Balance) {
                val moved = other.set(asShot, other.range.endInclusive, look)
                assertEquals("$look, $other", asShot.kelvin, moved.kelvin)
                assertEquals("$look, $other", asShot, other.reset(moved))
            }
            assertEquals(Adjustments(kelvin = 2000), Parameter.Balance.set(asShot, 2000f, look))
            assertEquals(untouched, Parameter.Balance.reset(asShot))
        }
    }

    /** Even if it is the balance that another film has of its own. */
    @Test fun keepsTheBalanceThatWasPickedOnEveryFilm() {
        val picked = Parameter.Balance.set(untouched, 4000f, Look.Tungsten)
        assertEquals(Adjustments(kelvin = 4000), picked)
        for (look in films) assertEquals(4000f, Parameter.Balance.of(picked, look))
        assertEquals(Adjustments(kelvin = 4000, glow = 2f), Parameter.Glow.set(picked, 2f, Look.NightCity))
    }
}
