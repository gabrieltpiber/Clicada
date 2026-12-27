package com.camapp.probe.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CameraKitTest {
    /** The tests of engine/src/kit.rs have the same formats for the other side. */
    @Test fun framesLikeItsBody() {
        val aspects = FilmBody.entries.associateWith { body ->
            listOf(true, false).map { CameraKit(body).frameAspect(landscape = it) }
        }
        val expected = mapOf(
            FilmBody.Super16 to listOf(5f / 3, 5f / 3),
            FilmBody.HalfFrame to listOf(3f / 4, 3f / 4),
            FilmBody.FullFrame to listOf(3f / 2, 2f / 3),
            FilmBody.MediumFormat to listOf(1f, 1f),
        )
        assertEquals(expected, aspects)
    }

    @Test fun startsWithAStandardLensOn35mmFilm() {
        assertEquals(CameraKit(FilmBody.FullFrame, Optic.Standard, focalMm = 35), CameraKit())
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
    }
}
