package com.camapp.probe.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CameraKitTest {
    /** The tests of engine/src/kit.rs have the same shapes for the other side. */
    @Test fun framesLikeItsAspectOnAnyBody() {
        val expected = mapOf(
            Aspect.Full to (4f / 3 to 3f / 4),
            Aspect.ThreeTwo to (3f / 2 to 2f / 3),
            Aspect.FourFive to (5f / 4 to 4f / 5),
            Aspect.Square to (1f to 1f),
            Aspect.Wide to (16f / 9 to 9f / 16),
        )
        for (body in FilmBody.entries) for (aspect in Aspect.entries) {
            val kit = CameraKit(body, aspect = aspect)
            val (lying, standing) = expected.getValue(aspect)
            assertEquals("$kit", lying, kit.frameAspect(landscape = true), 1e-6f)
            assertEquals("$kit", standing, kit.frameAspect(landscape = false), 1e-6f)
        }
    }

    @Test fun onlyTheFullSensorGoesByItsShape() {
        for (sensor in listOf(3f / 2, 2f / 3)) { // However it is told, the photo is held one way or the other.
            assertEquals(3f / 2, CameraKit().frameAspect(landscape = true, sensor), 1e-6f)
            assertEquals(2f / 3, CameraKit().frameAspect(landscape = false, sensor), 1e-6f)
            for (aspect in Aspect.entries - Aspect.Full) for (landscape in listOf(true, false)) {
                val kit = CameraKit(aspect = aspect)
                assertEquals("$aspect", kit.frameAspect(landscape), kit.frameAspect(landscape, sensor), 0f)
            }
        }
    }

    @Test fun aTapGoesThroughEveryAspectAndStartsOver() {
        val seen = generateSequence(Aspect.Full) { it.next }.take(Aspect.entries.size + 1).toList()
        assertEquals(Aspect.entries + Aspect.Full, seen)
    }

    @Test fun aSensorHasTheSameShapeHoweverItIsHeld() {
        assertEquals(4f / 3, sensorAspectOf(4080, 3060), 1e-6f)
        assertEquals(4f / 3, sensorAspectOf(3060, 4080), 1e-6f)
        assertEquals(1f, sensorAspectOf(3000, 3000), 0f)
    }

    @Test fun startsWithAStandardLensOn35mmFilmAndCutsNothing() {
        assertEquals(CameraKit(FilmBody.FullFrame, Optic.Standard, focalMm = 35, Aspect.Full), CameraKit())
    }

    @Test fun takesOnlyTheLensesThereAre() {
        for (focalMm in listOf(35, 50, 70)) assertEquals(focalMm, CameraKit(focalMm = focalMm).focalMm)
        for (focalMm in listOf(Int.MIN_VALUE, 0, 34, 51, Int.MAX_VALUE)) {
            assertThrows("$focalMm", IllegalArgumentException::class.java) { CameraKit(focalMm = focalMm) }
        }
    }

    /** The engine knows them by their places. */
    @Test fun keepsThePlacesThatTheEngineKnows() {
        assertEquals(listOf("Super16", "HalfFrame", "FullFrame", "MediumFormat"), FilmBody.entries.map { it.name })
        assertEquals(listOf("Standard", "SoftFocus", "VintageCompact", "PlasticGlass"), Optic.entries.map { it.name })
        assertEquals(listOf("Full", "ThreeTwo", "FourFive", "Square", "Wide"), Aspect.entries.map { it.name })
    }
}
