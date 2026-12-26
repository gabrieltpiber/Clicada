package com.camapp.probe

import androidx.compose.ui.graphics.ImageBitmap
import com.camapp.probe.Negatives.Negative
import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.Look
import java.io.File
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class CaptionTest {
    private val plain = Recipe(Look.Silver)
    private val full = Recipe(Look.Silver, grain = true, Adjustments(stops = 1f))
    private val neutral = Recipe(Look.Neutral)

    @Test fun namesAllThatWentIntoThePhoto() {
        assertEquals("Silver with grain and adjustments" to "40 × 30", captionOf(full, ready(full), ready(full)))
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
            captionOf(neutral, Scan.Developing, ready(full), compared = full),
        )
        assertEquals(
            "Developing Silver with grain and adjustments…" to "Still showing Silver",
            captionOf(full, Scan.Developing, ready(plain)),
        )
        val brighter = full.copy(adjustments = Adjustments(stops = 2f))
        assertEquals(
            "Developing changes…" to "Still showing the last one",
            captionOf(brighter, Scan.Developing, ready(full)),
        )
    }

    @Test fun saysHowFarTheOneOnItsWayIs() {
        val progress = RenderProgressState(done = 20, total = 47)
        assertEquals(
            "Developing Silver with grain and adjustments… 42%" to "Still showing Silver",
            captionOf(full, Scan.Developing, ready(plain), progress = progress),
        )
        val brighter = full.copy(adjustments = Adjustments(stops = 2f))
        assertEquals(
            "Developing changes… 42%" to "Still showing the last one",
            captionOf(brighter, Scan.Developing, ready(full), progress = progress),
        )
    }

    @Test fun tellsAFailureFromAPhotoThatIsStillToCome() {
        assertEquals("Silver" to "Not developed yet", captionOf(plain, Scan.Developing, finished = null))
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
        progress: RenderProgressState? = null,
    ): Pair<String, String> {
        val negative = Negative(File("CAM_1_1.dng"), modified = 1, size = 1)
        return caption(Frame(negative, recipe, scan, finished), compared, progress)
    }

    private fun ready(recipe: Recipe) = Scan.Ready(recipe, unseen, width = 40, height = 30, jpeg = ByteArray(0))

    /** Real bitmaps need Android. A caption never looks at one. */
    private val unseen = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ImageBitmap::class.java)) { _, method, _ ->
        error("${method.name} isn't expected here.")
    } as ImageBitmap
}
