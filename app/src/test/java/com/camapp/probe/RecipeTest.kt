package com.camapp.probe

import com.camapp.probe.Negatives.Negative
import com.camapp.probe.queue.CachedScan
import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.Aspect
import com.camapp.probe.render.CameraKit
import com.camapp.probe.render.FilmBody
import com.camapp.probe.render.GrainTexture
import com.camapp.probe.render.Look
import com.camapp.probe.render.Optic
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class RecipeTest {
    private val tuned = Adjustments(stops = -1.3f, kelvin = 4300, glow = .25f, lift = 1.7f)

    private val asShot = Adjustments(kelvin = Adjustments.AS_SHOT_BALANCE)

    @Test fun startsAsPlainDaylight() {
        assertEquals(Look.Daylight, Recipe().look)
        assertEquals("Daylight", Recipe().label)
    }

    @Test fun namesWhatWasAddedToTheLook() {
        assertEquals("Neutral", Recipe(Look.Neutral).label)
        assertEquals("Cyberpunk with grain", Recipe(Look.NightCity, grain = true).label)
        assertEquals("Silver with adjustments", Recipe(Look.Silver, adjustments = tuned).label)
        assertEquals("Silver with grain and adjustments", Recipe(Look.Silver, grain = true, tuned).label)
    }

    @Test fun neutralTakesNeitherGrainNorAdjustments() {
        assertEquals(Recipe(Look.Neutral), Recipe.of(Look.Neutral, grain = true, tuned))
        assertThrows(IllegalArgumentException::class.java) { Recipe(Look.Neutral, grain = true) }
        assertThrows(IllegalArgumentException::class.java) { Recipe(Look.Neutral, adjustments = tuned) }
    }

    @Test fun fallsBackToTheSameAdjustmentsWithoutGrainAndThenToNeutral() {
        val smooth = Recipe(Look.Midnight, grain = true, tuned).simpler
        assertEquals(Recipe(Look.Midnight, grain = false, tuned), smooth)
        assertEquals(Recipe(Look.Neutral), smooth?.simpler)
        assertNull(smooth?.simpler?.simpler)
    }

    @Test fun readsBackEveryRecipeItWrites() {
        val recipes = Look.entries.map { Recipe(it) } +
            Look.entries.map { Recipe.of(it, grain = true, tuned) } +
            Recipe(Look.Daylight, adjustments = Adjustments(stops = .1f + .2f)) +
            Look.entries.map { Recipe.of(it, grain = true, asShot) }
        for (recipe in recipes) assertEquals(recipe, Recipe.parse(recipe.format()))
    }

    @Test fun readsBackEveryKit() {
        for (body in FilmBody.entries) for (optic in Optic.entries) for (focal in listOf(35, 50, 70)) {
            val kit = CameraKit(body, optic, focal)
            for (recipe in listOf(Recipe(Look.Silver, grain = true, tuned, kit), Recipe(Look.Neutral, kit = kit))) {
                assertEquals(recipe, Recipe.parse(recipe.format()))
            }
            assertEquals(kit, parseKit(kit.format()))
        }
        for (aspect in Aspect.entries) {
            val recipe = Recipe(Look.Silver, grain = true, tuned, CameraKit(aspect = aspect), GrainTexture.Clouds)
            assertEquals(recipe, Recipe.parse(recipe.format()))
            assertEquals(recipe.kit, parseKit(recipe.kit!!.format()))
        }
    }

    /** What earlier versions wrote names no aspect. It has to stay readable, but nothing may be written like it. */
    @Test fun alwaysWritesTheAspectButReadsAKitWithoutOne() {
        val kit = CameraKit(FilmBody.HalfFrame, Optic.SoftFocus, 50)
        val earlier = "body=HalfFrame\noptic=SoftFocus\nfocal=50"
        assertEquals(kit, parseKit(earlier))
        for (aspect in Aspect.entries) {
            val cut = kit.copy(aspect = aspect)
            assertEquals("$earlier\naspect=${aspect.name}", cut.format())
            assertEquals(cut, parseKit(cut.format()))
        }
        assertEquals(CameraKit(aspect = Aspect.Wide), Recipe.parse("look=Silver\naspect=Wide")?.kit)
    }

    /**
     * Each body had a shape of its own before there were aspects, so such a scan can be cut in another way than its
     * recipe says by now. It only counts if nobody can make another one.
     */
    @Test fun aScanFromBeforeThereWereAspectsOnlyCountsWithoutItsOriginal() {
        val plain = "look=Silver\ngrain=true\nstops=0.0\nkelvin=0\nglow=1.0\nlift=0.0"
        val earlier = "$plain\nbody=HalfFrame\noptic=SoftFocus\nfocal=50\ntexture=Clouds"
        val kit = CameraKit(FilmBody.HalfFrame, Optic.SoftFocus, 50, Aspect.Full)
        val recipe = Recipe(Look.Silver, grain = true, kit = kit, texture = GrainTexture.Clouds)
        assertEquals(recipe, Recipe.parse(earlier))
        assertNotEquals(earlier, recipe.format())

        val scan = CachedScan(earlier, 3, 4, File("scan.jpg"), File("thumbnail.jpg"))
        assertFalse(scan.isOf(recipe, originalGone = false))
        assertTrue(scan.isOf(recipe, originalGone = true))
        for (other in listOf(recipe.smooth, recipe.copy(kit = null), recipe.copy(kit = kit.copy(aspect = Aspect.Square)))) {
            assertFalse("$other", scan.isOf(other, originalGone = true))
        }

        val today = scan.copy(recipe = recipe.format())
        for (gone in listOf(false, true)) assertTrue(today.isOf(recipe, gone))
        // Without a kit nothing has changed, so those scans are still found.
        assertTrue(scan.copy(recipe = plain).isOf(Recipe(Look.Silver, grain = true), originalGone = false))
    }

    /** Scans are found by this text, so a photo without a kit mustn't get another one. */
    @Test fun onlyAKitAddsToWhatIsWritten() {
        val plain = "look=Silver\ngrain=false\nstops=0.0\nkelvin=0\nglow=1.0\nlift=0.0"
        assertEquals(plain, Recipe(Look.Silver).format())
        assertNull(Recipe.parse(plain)?.kit)
        val kit = CameraKit(FilmBody.HalfFrame, Optic.SoftFocus, 50)
        assertEquals("$plain\nbody=HalfFrame\noptic=SoftFocus\nfocal=50\naspect=Full", Recipe(Look.Silver, kit = kit).format())
        assertNotEquals(Recipe(Look.Silver), Recipe(Look.Silver, kit = CameraKit()))
    }

    @Test fun aKitThatMakesNoSenseIsNotDropped() {
        for (field in listOf("body=Disc", "optic=", "focal=wide", "aspect=3:2")) {
            assertNull(field, Recipe.parse("look=Silver\n$field"))
            assertNull(field, parseKit(field))
        }
        assertEquals(CameraKit(focalMm = 70), Recipe.parse("look=Silver\nfocal=70")?.kit)
        assertNull(parseKit(""))
    }

    @Test fun theKitStaysWhateverElseChanges() {
        val kit = CameraKit(FilmBody.Super16, Optic.PlasticGlass, 70, Aspect.FourFive)
        val recipe = Recipe(Look.Silver, grain = true, tuned, kit)
        assertEquals(Recipe(Look.Ochre, grain = true, tuned, kit), recipe.revised(look = Look.Ochre))
        assertEquals(Recipe(Look.Silver, grain = false, tuned, kit), recipe.simpler)
        assertEquals(Recipe(Look.Neutral, kit = kit), recipe.simpler?.simpler)
        assertEquals(Recipe(Look.Neutral, kit = kit), recipe.neutral)
        assertNull(recipe.neutral.simpler)
        assertEquals(Recipe(Look.Neutral), Recipe().neutral)
    }

    /** What is already on phones has to stay readable, also after a field is added. */
    @Test fun readsWhatEarlierVersionsWrote() {
        val written = "look=Silver\ngrain=true\nstops=-0.5\nkelvin=3200\nglow=2.0\nlift=1.0"
        assertEquals(Recipe(Look.Silver, grain = true, Adjustments(-.5f, 3200, 2f, 1f)), Recipe.parse(written))
        assertEquals(GrainTexture.Crystals, Recipe.parse(written)?.texture)
        assertEquals(written, Recipe.parse(written)?.format())
        assertEquals(Recipe(Look.Midnight), Recipe.parse("look=Midnight"))
    }

    /** Photos count on this number from now on. */
    @Test fun writesTheBalanceOfTheCameraAsItsCode() {
        val written = "look=Silver\ngrain=false\nstops=0.0\nkelvin=1\nglow=1.0\nlift=0.0"
        assertEquals(written, Recipe(Look.Silver, adjustments = asShot).format())
        assertEquals(Recipe(Look.Silver, adjustments = asShot), Recipe.parse(written))
        assertEquals(Recipe(Look.Neutral), Recipe.parse("look=Neutral\nkelvin=1"))
    }

    /** Cyberpunk was called Night City at first, and recipes still have that name in them. */
    @Test fun reopensNightCityAsCyberpunk() {
        val written = "look=NightCity\ngrain=true\nstops=-0.5\nkelvin=4000\nglow=2.0\nlift=1.0"
        val recipe = Recipe.parse(written)
        assertEquals(Recipe(Look.NightCity, grain = true, Adjustments(-.5f, 4000, 2f, 1f)), recipe)
        assertEquals("Cyberpunk with grain and adjustments", recipe?.label)
        assertEquals(written, recipe?.format())
    }

    /** Ortho took its place in the picker, but not in what was already saved. */
    @Test fun reopensBlackSunAsItself() {
        val written = "look=BlackSun\ngrain=true\nstops=-0.5\nkelvin=5500\nglow=2.0\nlift=1.0"
        val recipe = Recipe.parse(written)
        assertEquals(Recipe(Look.BlackSun, grain = true, Adjustments(-.5f, 5500, 2f, 1f)), recipe)
        assertEquals("Black Sun with grain and adjustments", recipe?.label)
        assertEquals(written, recipe?.format())
    }

    @Test fun namesJpegsAfterTheLabelOfTheLook() {
        val negative = Negative(File("CAM_1_1.dng"), modified = 1, size = 1)
        val names = listOf("Neutral", "Tungsten", "Midnight", "Silver", "Cyberpunk", "Daylight", "Ochre",
            "Three-Strip", "Portrait", "Bleach Bypass", "Lagoon", "Instant", "Super 16", "Black Sun",
            "Ortho", "Overcast", "Afternoon", "Matinee", "Two-Strip", "Cross Process", "Chrome", "Redscale",
            "Pastel", "Velvet", "Expired")
        assertEquals(names.map { "CAM_1_1_$it.jpg" }, Look.entries.map { jpegName(negative, Recipe(it)) })
        assertEquals(
            "CAM_1_1_Cyberpunk_Grain_Adjusted.jpg",
            jpegName(negative, Recipe(Look.NightCity, grain = true, tuned)),
        )
        assertEquals(
            "CAM_1_1_Black Sun_Grain_Adjusted.jpg",
            jpegName(negative, Recipe(Look.BlackSun, grain = true, tuned)),
        )
    }

    /** Android would replace what shared storage can't have in a name, which ignores case as well. */
    @Test fun namesJpegsAsAndroidCanStoreThem() {
        val negative = Negative(File("CAM_1_1.dng"), modified = 1, size = 1)
        val names = Look.entries.map { jpegName(negative, Recipe.of(it, grain = true, tuned)) }
        for (name in names) assertTrue(name, Regex("[A-Za-z0-9_-]+( [A-Za-z0-9_-]+)*\\.jpg").matches(name))
        assertEquals(names.size, names.distinctBy { it.lowercase() }.size)
    }

    /** Recipes with crystals are written as before, or nobody would find their scans again. */
    @Test fun onlyCloudsAreWrittenAsATexture() {
        val crystals = Recipe(Look.Silver, grain = true)
        val clouds = crystals.revised(texture = GrainTexture.Clouds)
        assertFalse("texture" in crystals.format())
        assertEquals("${crystals.format()}\ntexture=Clouds", clouds.format())
        assertEquals("Silver with soft grain", clouds.label)
        for (recipe in listOf(clouds, clouds.copy(adjustments = tuned, kit = CameraKit()))) {
            assertEquals(recipe, Recipe.parse(recipe.format()))
        }
        assertNull(Recipe.parse("look=Silver\ngrain=true\ntexture=Sand"))
        val negative = Negative(File("CAM_1_1.dng"), modified = 1, size = 1)
        assertEquals("CAM_1_1_Silver_Soft Grain.jpg", jpegName(negative, clouds))
    }

    @Test fun getsSoftCloudsUnlessItHasGrain() {
        val kit = CameraKit(FilmBody.Super16)
        val clouds = Recipe(Look.Silver, grain = true, tuned, kit, GrainTexture.Clouds)
        assertEquals(clouds, Recipe(Look.Silver, adjustments = tuned, kit = kit).grainy)
        assertEquals(clouds, clouds.grainy)
        val crystals = clouds.copy(texture = GrainTexture.Crystals)
        assertEquals(crystals, crystals.grainy)
        assertEquals(clouds, crystals.smooth.grainy)
        assertEquals(Recipe(Look.Neutral), Recipe(Look.Neutral).grainy)
    }

    @Test fun newPhotosStartWithSoftCloudsOnAnyFilm() {
        assertEquals(Recipe(Look.Daylight, grain = true, texture = GrainTexture.Clouds), Recipe.starting())
        for (kit in listOf(null, CameraKit(FilmBody.Super16))) for (look in Look.entries) {
            val recipe = Recipe.starting(look, kit)
            assertEquals(look to kit, recipe.look to recipe.kit)
            assertEquals("$look", look.film, recipe.grain)
            assertEquals("$look", Recipe(look, kit = kit), recipe.smooth)
            assertFalse(recipe.adjusted)
            assertEquals(recipe, Recipe.parse(recipe.format()))
        }
    }

    @Test fun theQueueTakesEverythingButCrystals() {
        val kit = CameraKit(FilmBody.Super16)
        val clouds = Recipe(Look.Silver, grain = true, tuned, kit, GrainTexture.Clouds)
        for (recipe in listOf(clouds, clouds.smooth, clouds.neutral)) assertEquals(recipe, recipe.queued)
        assertEquals(clouds.smooth, clouds.copy(texture = GrainTexture.Crystals).queued)
    }

    @Test fun losesItsTextureWithItsGrain() {
        val clouds = Recipe(Look.Silver, grain = true, texture = GrainTexture.Clouds)
        assertEquals(Recipe(Look.Silver), clouds.smooth)
        assertEquals(Recipe(Look.Silver), clouds.simpler)
        assertEquals(Recipe(Look.Neutral), clouds.neutral)
        assertEquals(GrainTexture.Clouds, clouds.revised(look = Look.Ochre).texture)
        assertEquals(Recipe(Look.Silver), Recipe(Look.Silver).revised(texture = GrainTexture.Clouds))
        assertThrows(IllegalArgumentException::class.java) { Recipe(texture = GrainTexture.Clouds) }
    }

    @Test fun readsGrainOnlyAsItIsWritten() {
        assertEquals(Recipe(Look.Silver, grain = true), Recipe.parse("look=Silver\ngrain=true"))
        assertEquals(Recipe(Look.Silver), Recipe.parse("look=Silver\ngrain=false"))
        assertEquals(Recipe(Look.Silver), Recipe.parse("look=Silver"))
        for (damaged in listOf("", "tru", "TRUE", "1", "yes")) {
            assertNull(damaged, Recipe.parse("look=Silver\ngrain=$damaged"))
        }
    }

    /** A crash here would come back each time the photo or the app is reopened. */
    @Test fun survivesWhatItNeverWrites() {
        assertEquals(Recipe(Look.Neutral), Recipe.parse("look=Neutral\ngrain=true\nstops=1.0"))
        val nonsense = listOf("", "\u0000\u0000", "look=Sepia", "stops=1.0", "look=Silver\nstops=NaN",
            "look=Silver\nstops=99", "look=Silver\nkelvin=warm", "look=Silver\nkelvin=2")
        for (text in nonsense) assertNull(text, Recipe.parse(text))
    }
}
