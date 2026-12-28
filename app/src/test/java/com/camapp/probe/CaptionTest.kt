package com.camapp.probe

import androidx.compose.ui.graphics.ImageBitmap
import com.camapp.probe.Negatives.Negative
import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.CameraKit
import com.camapp.probe.render.FilmBody
import com.camapp.probe.render.Look
import java.io.File
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class CaptionTest {
    private val plain = Recipe(Look.Silver)
    private val full = Recipe(Look.Silver, grain = true, Adjustments(stops = 1f))
    private val neutral = Recipe(Look.Neutral)
    private val negative = Negative(File("CAM_1_1.dng"), modified = 1, size = 1)

    @Test fun namesAllThatWentIntoThePhoto() {
        assertEquals("Silver with grain and adjustments" to "40 × 30", captionOf(full, ready(full), ready(full)))
    }

    @Test fun describesThePhotoAndWhetherItIsTheOriginal() {
        val shown = ready(plain)
        val photo = "Silver render of ${negative.label}"
        val done = Frame(negative, plain, shown, shown)
        val developing = Frame(negative, plain, Scan.Developing(), shown)
        assertEquals(photo, done.describe(shown))
        assertEquals(photo, developing.describe(shown))
        assertEquals("$photo, as shot", done.describe(shown, showingOriginal = true))
        assertEquals("$photo, developing the original", developing.describe(shown, showingOriginal = true))
    }

    @Test fun namesAllThatThePhotoIsComparedWith() {
        assertEquals(
            "Neutral" to "Comparing with Silver with grain and adjustments",
            captionOf(neutral, ready(neutral), ready(neutral), compared = full),
        )
    }

    @Test fun tellsThePhotoOnScreenFromTheOneOnItsWay() {
        assertEquals(
            "Developing Neutral…" to "Still showing Silver with grain and adjustments",
            captionOf(neutral, Scan.Developing(), ready(full), compared = full),
        )
        assertEquals(
            "Developing Silver with grain and adjustments…" to "Still showing Silver",
            captionOf(full, Scan.Developing(), ready(plain)),
        )
        val brighter = full.copy(adjustments = Adjustments(stops = 2f))
        assertEquals(
            "Developing changes…" to "Still showing the last one",
            captionOf(brighter, Scan.Developing(), ready(full)),
        )
    }

    @Test fun tellsTheOriginalFromThePrintThatItIsComparedWith() {
        assertEquals(
            "Silver as shot" to "Comparing with Silver with grain and adjustments",
            captionOf(plain, ready(plain), ready(plain), compared = full),
        )
        // Only the camera or the numbers differ, which the labels don't say.
        val cropped = Recipe(Look.Silver, kit = CameraKit(FilmBody.HalfFrame))
        assertEquals(
            "Silver as shot" to "Comparing with your edit",
            captionOf(plain, ready(plain), ready(plain), compared = cropped),
        )
        assertEquals(
            "Neutral as shot" to "Comparing with your edit",
            captionOf(neutral, ready(neutral), ready(neutral), compared = cropped.neutral),
        )
    }

    /** The recipes are the same either way, so only the kind of comparison tells the two apart. */
    @Test fun tellsANeutralOriginalFromAComparisonWithNeutral() {
        val frame = Frame(negative, neutral, ready(neutral), ready(neutral))
        assertEquals(
            "Neutral as shot" to "Comparing with your edit",
            caption(frame, compared = plain, comparingOriginal = true),
        )
        assertEquals("Neutral" to "Comparing with Silver", caption(frame, compared = plain, comparingOriginal = false))
        val developing = Frame(negative, neutral, Scan.Developing(), ready(plain))
        assertEquals(
            "Developing Neutral as shot…" to "Still showing Silver",
            caption(developing, compared = plain, comparingOriginal = true),
        )
    }

    @Test fun saysThatTheOriginalIsOnItsWay() {
        val developing = Scan.Developing(RenderProgressState(done = 20, total = 47))
        assertEquals(
            "Developing Silver as shot… 42%" to "Still showing Silver with grain and adjustments",
            captionOf(plain, developing, ready(full), compared = full),
        )
        val cropped = Recipe(Look.Silver, kit = CameraKit(FilmBody.HalfFrame))
        assertEquals(
            "Developing Silver as shot…" to "Still showing the last one",
            captionOf(plain, Scan.Developing(), ready(cropped), compared = cropped),
        )
        assertEquals(
            "Silver as shot" to "Couldn't develop",
            captionOf(plain, Scan.Failed("Broken."), ready(full), compared = full),
        )
    }

    @Test fun saysHowFarTheOneOnItsWayIs() {
        val progress = RenderProgressState(done = 20, total = 47)
        assertEquals(
            "Developing Silver with grain and adjustments… 42%" to "Still showing Silver",
            captionOf(full, Scan.Developing(progress), ready(plain)),
        )
        val brighter = full.copy(adjustments = Adjustments(stops = 2f))
        assertEquals(
            "Developing changes… 42%" to "Still showing the last one",
            captionOf(brighter, Scan.Developing(progress), ready(full)),
        )
    }

    /** Or a screen reader would announce each band. */
    @Test fun canLeaveOutHowFarThatIs() {
        val developing = Scan.Developing(RenderProgressState(done = 20, total = 47))
        val frame = Frame(negative, neutral, developing, ready(plain))
        assertEquals("Developing Neutral…" to "Still showing Silver", caption(frame, compared = null, withProgress = false))
    }

    @Test fun tellsAFailureFromAPhotoThatIsStillToCome() {
        assertEquals("Silver" to "Not developed yet", captionOf(plain, Scan.Developing(), finished = null))
        assertEquals("Silver" to "Couldn't develop", captionOf(plain, Scan.Failed("Broken."), finished = null))
        // The older photo makes way for the failure, so the caption can't be about that.
        assertEquals(
            "Silver with grain and adjustments" to "Couldn't develop",
            captionOf(full, Scan.Failed("Broken."), ready(plain)),
        )
    }

    private fun captionOf(
        recipe: Recipe,
        scan: Scan,
        finished: Scan.Ready?,
        compared: Recipe? = null,
    ): Pair<String, String> = caption(Frame(negative, recipe, scan, finished), compared)

    private fun ready(recipe: Recipe) = Scan.Ready(recipe, unseen, width = 40, height = 30, jpeg = ByteArray(0))

    /** Real bitmaps need Android. A caption never looks at one. */
    private val unseen = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ImageBitmap::class.java)) { _, method, _ ->
        error("${method.name} isn't expected here.")
    } as ImageBitmap
}
