package com.camapp.probe

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.*
import org.junit.Test

/** Where a closer look begins is the [Zoom.focus] of the photo on the stage. */
class ZoomTest {
    private class Case(val photo: Size, val stage: Size, val fitted: Size)

    private val landscape = Size(4000f, 3000f)
    private val portrait = Size(3000f, 4000f)
    private val upright = Size(1000f, 2000f)
    private val sideways = Size(2000f, 1000f)

    /** Each leaves bars on two sides of the stage. */
    private val cases = listOf(
        Case(landscape, upright, Size(1000f, 750f)),
        Case(portrait, upright, Size(1000f, 4000 / 3f)),
        Case(landscape, sideways, Size(4000 / 3f, 1000f)),
        Case(portrait, sideways, Size(750f, 1000f)),
    )

    /** Far more than any photo can be moved. */
    private val far = 1_000_000f

    private fun zoom(photo: Size, stage: Size, scale: Float = 1f) = Zoom(CoroutineScope(EmptyCoroutineContext)).apply {
        fit(photo, stage)
        pinch(Offset(stage.width / 2, stage.height / 2), Offset.Zero, scale)
    }

    private fun Zoom.pan(x: Float, y: Float) = pinch(Offset.Zero, Offset(x, y), 1f)

    private fun assertFocus(x: Float, y: Float, zoom: Zoom) {
        assertEquals("Across", x, zoom.focus.x, 1e-4f)
        assertEquals("Down", y, zoom.focus.y, 1e-4f)
    }

    @Test fun centersThePhotoBetweenTheBars() {
        assertEquals(Rect(0f, 625f, 1000f, 1375f), fittedRect(landscape, upright))
        assertEquals(Rect(625f, 0f, 1375f, 1000f), fittedRect(portrait, sideways))
    }

    @Test fun theWholePhotoIsLookedAtInTheMiddle() {
        assertEquals(Offset(.5f, .5f), Zoom(CoroutineScope(EmptyCoroutineContext)).focus) // Before it has a size.
        for (case in cases) {
            val zoom = zoom(case.photo, case.stage)
            assertEquals(Offset(.5f, .5f), zoom.focus)
            // There is nowhere to go, and no way to make it smaller.
            zoom.pinch(Offset.Zero, Offset(300f, -300f), .5f)
            assertEquals(1f, zoom.scale, 0f)
            assertEquals(Offset(.5f, .5f), zoom.focus)
        }
    }

    /** As another camera body does. */
    @Test fun keepsToThePhotoOnceItIsCroppedOnTheSameStage() {
        val zoom = zoom(portrait, upright, scale = 2f)
        zoom.pan(-far, -far)
        assertFocus(.75f, .625f, zoom)
        zoom.fit(landscape, upright)
        // Now only 1500 high, it has no reason to leave the middle of a stage of 2000.
        assertFocus(.75f, .5f, zoom)
    }

    @Test fun followsThePhotoRatherThanTheStage() {
        for (case in cases) {
            val zoom = zoom(case.photo, case.stage, 4f)
            assertFocus(.5f, .5f, zoom)
            // A tenth of the enlarged photo to the left and down.
            zoom.pan(-.1f * 4 * case.fitted.width, .1f * 4 * case.fitted.height)
            assertFocus(.6f, .4f, zoom)
        }
    }

    @Test fun stopsAtEveryEdge() {
        for (case in cases) {
            val zoom = zoom(case.photo, case.stage, 4f)
            // Half of what the stage shows of the photo.
            val x = case.stage.width / (2 * 4 * case.fitted.width)
            val y = case.stage.height / (2 * 4 * case.fitted.height)
            zoom.pan(far, far)
            assertFocus(x, y, zoom)
            zoom.pan(-far, 0f)
            assertFocus(1 - x, y, zoom)
            zoom.pan(0f, -far)
            assertFocus(1 - x, 1 - y, zoom)
            zoom.pan(far, 0f)
            assertFocus(x, 1 - y, zoom)
        }
    }

    /** At twice the size, the photo fills the stage one way and still has bars the other way. */
    @Test fun staysInTheMiddleBetweenTheBarsThatAreLeft() {
        val low = zoom(landscape, upright, 2f)
        low.pan(far, far)
        assertFocus(.25f, .5f, low)
        low.pan(-far, -far)
        assertFocus(.75f, .5f, low)

        val narrow = zoom(portrait, sideways, 2f)
        narrow.pan(far, far)
        assertFocus(.5f, .25f, narrow)
        narrow.pan(-far, -far)
        assertFocus(.5f, .75f, narrow)
    }

    @Test fun aPinchKeepsWhatIsBetweenTheFingers() {
        val zoom = zoom(landscape, Size(2000f, 1500f))
        // A quarter across and down is still at a quarter of the stage, which now shows half of the photo.
        zoom.pinch(Offset(500f, 375f), Offset.Zero, 2f)
        assertFocus(.375f, .375f, zoom)
        zoom.pinch(Offset(500f, 375f), Offset.Zero, 100f)
        assertEquals(8f, zoom.scale, 0f)
        assertFocus(.25f + .25f / 8, .25f + .25f / 8, zoom)
    }

    @Test fun anotherStageMovesThePhotoBackInside() {
        val zoom = zoom(landscape, Size(1000f, 1000f), 4f)
        zoom.pan(far, far)
        assertFocus(1 / 8f, 1 / 6f, zoom)
        zoom.fit(landscape, upright)
        assertFocus(1 / 8f, 1 / 3f, zoom)
    }
}
