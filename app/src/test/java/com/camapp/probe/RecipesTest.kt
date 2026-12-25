package com.camapp.probe

import com.camapp.probe.Negatives.Negative
import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.Look
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecipesTest {
    @get:Rule val folder = TemporaryFolder()

    private val directory by lazy { File(folder.root, "recipes") }
    private val first = Negative(File("CAM_1_1.dng"), modified = 1, size = 1)
    private val second = Negative(File("IMP_1_1.dng"), modified = 1, size = 1)
    private val silver = Recipe(Look.Silver, adjustments = Adjustments(stops = 1.5f, kelvin = 5000, glow = 0f, lift = -1f))

    @Test fun remembersTheLastRecipeOfEachNegative() {
        Recipes(directory).save(first, Recipe(Look.Midnight))
        Recipes(directory).save(second, Recipe(Look.Neutral))
        Recipes(directory).save(first, silver)

        assertEquals(silver, Recipes(directory).find(first))
        assertEquals(Recipe(Look.Neutral), Recipes(directory).find(second))
    }

    @Test fun findsNothingForANegativeThatWasNeverDeveloped() = assertNull(Recipes(directory).find(first))

    @Test fun leavesOutGrainAndKeepsTheRest() {
        Recipes(directory).save(first, silver.copy(grain = true))

        assertEquals(silver, Recipes(directory).find(first))
    }

    @Test fun findsNothingInADamagedFileAndReplacesIt() {
        Recipes(directory).save(first, silver)
        directory.listFiles()!!.single().writeBytes(ByteArray(64) { -1 })
        assertNull(Recipes(directory).find(first))

        Recipes(directory).save(first, silver)
        assertEquals(silver, Recipes(directory).find(first))
    }

    @Test fun ignoresAWriteThatWasCutShort() {
        Recipes(directory).save(first, silver)
        val file = directory.listFiles()!!.single()
        File(directory, "${file.name}.part").writeText("look=Mid")
        assertEquals(silver, Recipes(directory).find(first))

        Recipes(directory).save(first, Recipe(Look.Midnight))
        assertEquals(Recipe(Look.Midnight), Recipes(directory).find(first))
        assertEquals(listOf(file.name), directory.list()!!.toList())
    }

    @Test fun reportsAFolderItCannotWriteTo() {
        directory.writeText("in the way")

        assertThrows(IOException::class.java) { Recipes(directory).save(first, silver) }
        assertNull(Recipes(directory).find(first))
    }
}
