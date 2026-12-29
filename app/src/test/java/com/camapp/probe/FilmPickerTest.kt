package com.camapp.probe

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.unit.dp
import com.camapp.probe.render.Look
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FilmPickerTest {
    /** The sheet of films shows these, with the numbers of their places. */
    @Test fun offersOrthoInPlaceOfBlackSun() {
        val labels = listOf("Tungsten", "Cyberpunk", "Daylight", "Midnight", "Silver", "Neutral", "Ochre",
            "Three-Strip", "Portrait", "Bleach Bypass", "Lagoon", "Instant", "Super 16", "Ortho", "Overcast",
            "Afternoon", "Matinee", "Two-Strip", "Cross Process", "Chrome", "Redscale", "Pastel", "Velvet",
            "Expired")
        assertEquals(labels, pickerLooks.map { it.label })
        assertEquals(listOf(Look.BlackSun), Look.entries - pickerLooks)
    }

    /** Upright and lying down, also with large letters. */
    @Test fun standsInFullRowsOfCartonsThatCanBeRead() {
        for ((wide, columns, rows) in listOf(Triple(false, 3, 8), Triple(true, 6, 4))) {
            for (height in listOf(280, 640, 1200)) for (fontScale in listOf(.85f, 1f, 1.3f)) {
                val shelf = FilmShelf(wide, height.dp, fontScale)
                assertEquals(columns to rows, shelf.columns to shelf.rows)
                assertEquals("There is a gap at the end", pickerLooks.size, columns * rows)
                assertTrue("${shelf.share}", shelf.share >= 104.dp * maxOf(fontScale, 1f))
            }
        }
        // With room to spare, they fill the sheet to the end, and otherwise they scroll.
        assertEquals(147.dp, FilmShelf(wide = false, 1200.dp, fontScale = 1f).share)
        assertEquals(104.dp, FilmShelf(wide = false, 640.dp, fontScale = 1f).share)
        assertEquals(104.dp, FilmShelf(wide = true, 280.dp, fontScale = 1f).share)
    }

    @Test fun opensWhereTheChosenFilmIsInSight() {
        for (wide in listOf(false, true)) for (height in HEIGHTS) {
            val shelf = FilmShelf(wide, height.dp, fontScale = 1f)
            for (look in pickerLooks) {
                val first = shelf.firstShown(look)
                assertEquals(0, first % shelf.columns)
                val row = pickerLooks.indexOf(look) / shelf.columns - first / shelf.columns
                assertTrue("$look is in row $row of ${shelf.rowsInSight}", row in 0 until shelf.rowsInSight)
            }
        }
        // No further than it takes, and nowhere for a film that isn't there.
        val shelf = FilmShelf(wide = false, 640.dp, fontScale = 1f)
        assertEquals(0, shelf.firstShown(Look.Afternoon))
        assertEquals(3, shelf.firstShown(Look.Chrome))
        assertEquals(6, shelf.firstShown(Look.Expired))
        assertEquals(0, shelf.firstShown(Look.BlackSun))
    }

    /** Six rows of 104 dp and the five gaps between them take 639 dp. */
    @Test fun countsEveryRowThatFits() {
        fun inSight(height: Int, wide: Boolean = false) = FilmShelf(wide, height.dp, fontScale = 1f).rowsInSight
        assertEquals(listOf(5, 6, 6, 6), listOf(638, 639, 640, 745).map { inSight(it) })
        assertEquals(listOf(7, 8, 8), listOf(746, 856, 1200).map { inSight(it) })
        assertEquals(listOf(1, 2, 2, 3, 4), listOf(90, 211, 280, 318, 640).map { inSight(it, wide = true) })
    }

    /** From wherever it opens, down to the gap under the last row. */
    @Test fun leavesNoBlankStripUnderTheLastRow() {
        for (wide in listOf(false, true)) for (height in HEIGHTS) {
            val shelf = FilmShelf(wide, height.dp, fontScale = 1f)
            for (look in pickerLooks) {
                val rows = shelf.rows - shelf.firstShown(look) / shelf.columns
                assertTrue("$look has $rows rows in $height dp", rows >= shelf.rowsInSight)
            }
            val last = shelf.firstShown(pickerLooks.last())
            assertEquals((shelf.rows - shelf.rowsInSight) * shelf.columns, last)
        }
        val shelf = FilmShelf(wide = false, 640.dp, fontScale = 1f)
        val left = shelf.rows - shelf.firstShown(Look.Expired) / shelf.columns
        assertTrue((shelf.share + FilmShelf.GAP) * left >= 640.dp)
    }

    /** Whether the activity is made anew or not. */
    @Test fun findsTheChosenFilmAgainOnAShelfOfAnotherShape() {
        val upright = FilmShelf(wide = false, 640.dp, fontScale = 1f)
        val lying = FilmShelf(wide = true, 280.dp, fontScale = 1f)
        assertEquals(6, upright.firstShown(Look.Expired))
        assertEquals(12, lying.firstShown(Look.Expired))

        fun save(shelf: FilmShelf, place: LazyGridState) =
            with(shelf.placeSaver) { checkNotNull(SaverScope { true }.save(place)) }
        val scrolled = save(upright, LazyGridState(3, 40))
        val back = checkNotNull(FilmShelf(wide = false, 700.dp, fontScale = 1f).placeSaver.restore(scrolled))
        assertEquals(3 to 40, back.firstVisibleItemIndex to back.firstVisibleItemScrollOffset)
        // Without a place to go back to, it opens at the chosen film.
        assertNull(lying.placeSaver.restore(scrolled))
        assertNull(upright.placeSaver.restore(save(lying, LazyGridState(12, 0))))
    }

    private companion object {
        val HEIGHTS = listOf(90, 280, 639, 640, 700, 1200)
    }
}
