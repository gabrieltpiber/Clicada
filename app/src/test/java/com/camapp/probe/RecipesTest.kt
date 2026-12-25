package com.camapp.probe

import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.Look
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecipesTest {
    @get:Rule val folder = TemporaryFolder()

    private val directory by lazy { folder.newFolder("recipes") }
    private val recipes by lazy { Recipes(directory) }
    private val original = File("CAM_1_1.dng")
    private val silver = Recipe(Look.Silver, adjustments = Adjustments(stops = 1.5f, kelvin = 5000, glow = 0f, lift = -1f))

    @Test fun findsWhatAnOlderVersionSavedForEachNegative() {
        File(directory, "CAM_1_1.recipe").writeText(silver.format())
        File(directory, "IMP_1_1.recipe").writeText("look=Neutral")

        assertEquals(silver.format(), recipes.find(original))
        assertEquals(Recipe(Look.Neutral).format(), recipes.find(File("IMP_1_1.dng")))
        assertNull(recipes.find(File("CAM_2_1.dng")))
    }

    /** The picker no longer offers it, so a photo that lost it here could never get it back. */
    @Test fun findsBlackSunWithItsAdjustments() {
        val written = "look=BlackSun\ngrain=false\nstops=-0.5\nkelvin=5000\nglow=2.0\nlift=1.0"
        File(directory, "CAM_1_1.recipe").writeText(written)
        assertEquals(written, recipes.find(original))
    }

    @Test fun findsNothingInADamagedFile() {
        File(directory, "CAM_1_1.recipe").writeBytes(ByteArray(64) { -1 })
        assertNull(recipes.find(original))
    }

    @Test fun clearsThemAll() {
        File(directory, "CAM_1_1.recipe").writeText(silver.format())
        File(directory, "CAM_1_1.recipe.part").writeText("look=Mid")
        recipes.clear()
        assertFalse(directory.exists())
        assertNull(recipes.find(original))
        recipes.clear() // There is nothing left to do.
    }
}
