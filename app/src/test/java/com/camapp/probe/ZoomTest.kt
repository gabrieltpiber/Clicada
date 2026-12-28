package com.camapp.probe

import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.FilterQuality
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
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
        assertEquals(12f, zoom.scale, 0f)
        assertFocus(.25f + .25f / 12, .25f + .25f / 12, zoom)
    }

    @Test fun anotherStageMovesThePhotoBackInside() {
        val zoom = zoom(landscape, Size(1000f, 1000f), 4f)
        zoom.pan(far, far)
        assertFocus(1 / 8f, 1 / 6f, zoom)
        zoom.fit(landscape, upright)
        assertFocus(1 / 8f, 1 / 3f, zoom)
    }

    @Test fun goesUntilAPixelOfThePhotoTakesUpSixOfTheScreen() {
        for (case in cases) {
            val zoom = zoom(case.photo, case.stage, far)
            assertEquals(case.photo.width / case.fitted.width, zoom.nativeScale, 1e-4f)
            assertEquals(6f, case.fitted.width * zoom.scale / case.photo.width, 1e-3f)
        }
    }

    @Test fun aSmallPhotoCanStillBeEnlarged() {
        val zoom = zoom(Size(400f, 300f), Size(1000f, 1000f), far)
        assertEquals(.4f, zoom.nativeScale, 1e-4f)
        assertEquals(8f, zoom.scale, 0f)
    }

    @Test fun startsWithoutKnowingThePhoto() {
        val zoom = Zoom(CoroutineScope(EmptyCoroutineContext))
        assertEquals(1f, zoom.nativeScale, 0f)
        assertEquals(8f, zoom.maxScale, 0f)
        assertEquals(FilterQuality.High, zoom.filterQuality)
    }

    @Test fun aDoubleTapGoesToThePixelsOfThePhotoAndBack() {
        val zoom = gliding(FrameClock())
        zoom.fit(portrait, bench)
        zoom.toggle(Offset(250f, 250f))
        assertEquals(4f, zoom.nativeScale, 0f)
        assertEquals(4f, zoom.scale, 0f)
        assertEquals(FilterQuality.None, zoom.filterQuality)
        // The tap was on a sixth across and a quarter down, which stays 250 to the left of and above the middle.
        assertFocus(1 / 6f + 250 / 3000f, 1 / 4f + 250 / 4000f, zoom)
        zoom.toggle()
        assertEquals(1f, zoom.scale, 0f)
        assertFocus(.5f, .5f, zoom)
    }

    @Test fun aDoubleTapOnASmallPhotoStillGoesCloser() {
        val zoom = gliding(FrameClock())
        zoom.fit(Size(400f, 300f), bench)
        zoom.toggle()
        assertEquals(2.5f, zoom.scale, 0f)
        zoom.toggle()
        assertEquals(1f, zoom.scale, 0f)
    }

    @Test fun aDoubleTapGoesAllTheWayToThePixelsOfALargePhoto() {
        val zoom = gliding(FrameClock())
        zoom.fit(Size(9000f, 12000f), bench)
        zoom.toggle()
        assertEquals(12f, zoom.nativeScale, 0f)
        assertEquals(12f, zoom.scale, 0f)
        assertEquals(FilterQuality.None, zoom.filterQuality)
    }

    @Test fun showsCrispPixelsOnceEachHasOneOfTheScreen() {
        val center = Offset(500f, 500f)
        val zoom = zoom(portrait, bench) // One to one at 4.
        assertEquals(FilterQuality.High, zoom.filterQuality)
        zoom.pinch(center, Offset.Zero, 3.5f)
        assertEquals(FilterQuality.High, zoom.filterQuality)
        zoom.pinch(center, Offset.Zero, 4 / 3.5f)
        assertEquals(4f, zoom.scale, 0f)
        assertEquals(FilterQuality.None, zoom.filterQuality)
        zoom.pinch(center, Offset.Zero, 1.01f)
        assertEquals(FilterQuality.None, zoom.filterQuality)
        zoom.pinch(center, Offset.Zero, .5f)
        assertEquals(FilterQuality.High, zoom.filterQuality)
    }

    /** The whole photo is smooth even where the stage has more pixels than it. */
    @Test fun aSmallPhotoIsCrispOnceItIsEnlarged() {
        val zoom = zoom(Size(400f, 300f), bench)
        assertEquals(FilterQuality.High, zoom.filterQuality)
        zoom.pinch(Offset(500f, 500f), Offset.Zero, 1.5f)
        assertEquals(FilterQuality.None, zoom.filterQuality)
    }

    @Test fun aPhotoOfAnotherShapeHasItsOwnPixels() {
        val zoom = zoom(portrait, bench, 4f)
        assertEquals(4f, zoom.nativeScale, 0f)
        assertEquals(24f, zoom.maxScale, 0f)
        assertEquals(FilterQuality.None, zoom.filterQuality)
        zoom.fit(Size(6000f, 4500f), bench)
        assertEquals(6f, zoom.nativeScale, 0f)
        assertEquals(36f, zoom.maxScale, 0f)
        assertEquals(4f, zoom.scale, 0f)
        assertEquals(FilterQuality.High, zoom.filterQuality)
        zoom.fit(Size(400f, 300f), bench)
        assertEquals(.4f, zoom.nativeScale, 1e-4f)
        assertEquals(8f, zoom.maxScale, 0f)
        assertEquals(4f, zoom.scale, 0f)
        assertEquals(FilterQuality.None, zoom.filterQuality)
    }

    @Test fun fullscreenKeepsThePlaceAndTheScale() {
        val zoom = zoom(portrait, bench, 3f)
        zoom.pan(-600f, 800f)
        val focus = zoom.focus
        assertEquals(FilterQuality.High, zoom.filterQuality)
        zoom.fit(portrait, fullscreen)
        assertEquals(3f, zoom.scale, 0f)
        assertFocus(focus.x, focus.y, zoom)
        // The same scale is past one to one on the larger stage.
        assertEquals(FilterQuality.None, zoom.filterQuality)
        zoom.fit(portrait, bench)
        assertEquals(3f, zoom.scale, 0f)
        assertFocus(focus.x, focus.y, zoom)
        assertEquals(FilterQuality.High, zoom.filterQuality)
    }

    @Test fun fullscreenNeedsLessScaleForTheSamePixels() {
        val zoom = zoom(portrait, bench, far)
        assertEquals(24f, zoom.scale, 0f)
        zoom.pan(-1000f, 2000f)
        val focus = zoom.focus
        zoom.fit(portrait, fullscreen)
        assertEquals(12f, zoom.maxScale, 0f)
        assertEquals(12f, zoom.scale, 0f)
        assertFocus(focus.x, focus.y, zoom)
        // It could go closer again now, but doesn't by itself.
        zoom.fit(portrait, bench)
        assertEquals(24f, zoom.maxScale, 0f)
        assertEquals(12f, zoom.scale, 0f)
        assertFocus(focus.x, focus.y, zoom)
    }

    @Test fun staysInsideAtACornerOnTheWayToFullscreenAndBack() {
        val zoom = zoom(portrait, bench, far)
        zoom.pan(far, far)
        zoom.fit(portrait, fullscreen)
        // A stage of 1500 x 2500 at the corner of a photo that is now 18000 x 24000.
        assertFocus(750 / 18000f, 1250 / 24000f, zoom)
        zoom.fit(portrait, bench)
        // Of 9000 x 12000, the stage of 1000 x 1000 has to move to stay inside only across.
        assertFocus(500 / 9000f, 1250 / 24000f, zoom)
    }

    @Test fun aStageWithoutRoomChangesNothing() {
        val zoom = zoom(portrait, bench, far)
        zoom.pan(-1000f, 2000f)
        val focus = zoom.focus
        zoom.fit(portrait, Size.Zero)
        zoom.fit(portrait, Size(1000f, 0f))
        assertEquals(24f, zoom.scale, 0f)
        assertEquals(focus, zoom.focus)
    }

    @Test fun aPhotoWithoutASizeChangesNothing() {
        val fresh = gliding(FrameClock())
        val close = zoom(portrait, bench, 3f)
        close.pan(-600f, 800f)
        val focus = close.focus
        val endless = Size(Float.POSITIVE_INFINITY, 3000f)
        for (photo in listOf(Size.Zero, Size(0f, 3000f), Size(4000f, 0f), endless, Size(4000f, Float.NaN))) {
            fresh.fit(photo, bench)
            assertEquals(1f, fresh.nativeScale, 0f)
            assertEquals(8f, fresh.maxScale, 0f)
            close.fit(photo, bench)
            assertEquals(4f, close.nativeScale, 0f)
            assertEquals(3f, close.scale, 0f)
            assertEquals(focus, close.focus)
        }
        fresh.toggle()
        assertEquals(2.5f, fresh.scale, 0f)
        assertEquals(Offset.Zero, fresh.offset)
    }

    @Test fun anImpossiblePinchChangesNothing() {
        val zoom = zoom(portrait, bench, 3f)
        val focus = zoom.focus
        for (factor in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            zoom.pinch(Offset.Zero, Offset(10f, 10f), factor)
            assertEquals(3f, zoom.scale, 0f)
            assertEquals(focus, zoom.focus)
        }
    }

    /** The way there was meant for the old stage. */
    @Test fun anotherStageEndsAGlideWhereItWasGoing() {
        val zoom = gliding(FrameClock(frames = 3))
        zoom.fit(portrait, bench)
        zoom.toggle()
        assertTrue("Stopped at ${zoom.scale}", zoom.scale > 1f && zoom.scale < 4f)
        zoom.fit(portrait, fullscreen)
        assertEquals(4f, zoom.scale, 0f)
        assertFocus(.5f, .5f, zoom)
    }

    /** What is tapped this close to the edge can't stay in place, or the photo would leave the stage. */
    @Test fun aGlideToTheEdgeEndsInTheSamePlaceWhenItIsCutShort() {
        for (frames in listOf(3, Int.MAX_VALUE)) {
            val zoom = gliding(FrameClock(frames))
            zoom.fit(portrait, bench)
            zoom.toggle(Offset(125f, 250f))
            assertEquals("After $frames frames", frames == Int.MAX_VALUE, zoom.scale == 4f)
            zoom.fit(portrait, fullscreen)
            assertEquals(4f, zoom.scale, 0f)
            assertFocus(1 / 6f, .3125f, zoom)
        }
    }

    private val bench = Size(1000f, 1000f)
    private val fullscreen = Size(1500f, 2500f)

    private fun gliding(clock: FrameClock) = Zoom(CoroutineScope(Dispatchers.Unconfined + clock))

    /** Has an animation run at once, or get stuck after so many [frames]. */
    private class FrameClock(private var frames: Int = Int.MAX_VALUE) : MonotonicFrameClock {
        private var nanos = 0L

        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            if (frames-- <= 0) awaitCancellation()
            nanos += 16_000_000
            return onFrame(nanos)
        }
    }
}
