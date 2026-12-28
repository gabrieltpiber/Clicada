package com.camapp.probe

import androidx.compose.ui.geometry.Offset
import com.camapp.probe.render.Aspect
import com.camapp.probe.render.CameraKit
import com.camapp.probe.render.FilmBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FramingTest {
    /** The finder of an S23 held upright, in dp. */
    private val finder = 360f to 420f
    private val margin = 7f

    private fun layout(framing: Framing) = FinderLayout(finder.first, finder.second, margin, framing)

    /** The part of a photo that engine/src/kit.rs keeps, as shares of its width and height. */
    private fun crop(aspect: Float, picture: Float, zoom: Float) =
        if (aspect >= picture) 1 / zoom to picture / aspect / zoom else aspect / picture / zoom to 1 / zoom

    @Test fun framesWhatTheEngineCrops() {
        for (aspect in Aspect.entries) for (focal in CameraKit.FOCALS) for (landscape in listOf(true, false)) {
            val framing = Framing.of(CameraKit(focalMm = focal, aspect = aspect), landscape, turned = false, SENSOR)
            val photo = if (landscape) SENSOR else 1 / SENSOR
            val layout = layout(framing)
            val shown = layout.picture(photo)
            val (across, down) = crop(framing.aspect, photo, focal / 35f)
            assertEquals("$aspect at $focal", across, layout.frame.width / shown.width, 1e-4f)
            assertEquals("$aspect at $focal", down, layout.frame.height / shown.height, 1e-4f)
            assertEquals(photo, shown.width / shown.height, 1e-4f)
        }
    }

    /** The frame and the picture behind it are the same then, on a sensor of any shape. */
    @Test fun theFullSensorIsAllInTheFrame() {
        for (sensor in listOf(SENSOR, 3f / 2, 16f / 9)) for (body in FilmBody.entries) {
            for (landscape in listOf(true, false)) for (turned in listOf(true, false)) {
                val layout = layout(Framing.of(CameraKit(body), landscape, turned, sensor))
                val shown = layout.picture(if (landscape != turned) sensor else 1 / sensor)
                assertEquals(shown.width, layout.frame.width, 1e-2f)
                assertEquals(shown.height, layout.frame.height, 1e-2f)
            }
        }
    }

    @Test fun theFrameIsAsLargeAsFitsInTheMiddle() {
        for (aspect in Aspect.entries) for (landscape in listOf(true, false)) {
            val framing = Framing.of(CameraKit(aspect = aspect), landscape, turned = false, SENSOR)
            val frame = layout(framing).frame
            assertEquals(framing.aspect, frame.width / frame.height, 1e-4f)
            assertEquals(0f, (frame.center - Offset(180f, 210f)).getDistance(), 1e-3f)
            val gaps = listOf(frame.left, frame.top)
            assertEquals(margin, gaps.min(), 1e-3f)
        }
    }

    @Test fun zoomingMovesOnlyThePicture() {
        val wide = layout(Framing.of(CameraKit(), landscape = false, turned = false, SENSOR))
        val long = layout(Framing.of(CameraKit(focalMm = 70), landscape = false, turned = false, SENSOR))
        assertEquals(wide.frame, long.frame)
        assertEquals(wide.picture(.75f).width * 2, long.picture(.75f).width, 1e-3f)
    }

    /** As with a phone held sideways while its screen doesn't rotate. */
    @Test fun aTurnedPhotoLiesOnItsSide() {
        val classic = CameraKit(aspect = Aspect.ThreeTwo)
        assertEquals(3f / 2, Framing.of(classic, landscape = true, turned = false, SENSOR).aspect, 1e-6f)
        assertEquals(2f / 3, Framing.of(classic, landscape = true, turned = true, SENSOR).aspect, 1e-6f)
        assertEquals(3f / 4, Framing.of(CameraKit(), landscape = true, turned = true, SENSOR).aspect, 1e-6f)
    }

    @Test fun survivesAFinderWithoutRoom() {
        val frame = FinderLayout(0f, 0f, margin, Framing(1.5f, 1f)).frame
        assertTrue(frame.width > 0 && frame.height > 0)
    }

    @Test fun countsTheFramesAndStartsOverAfter999() {
        assertEquals("001", counterReading(1))
        assertEquals("014", counterReading(14))
        assertEquals("999", counterReading(999))
        assertEquals("001", counterReading(1000))
        assertEquals("002", counterReading(1001))
    }

    @Test fun theDarkroomKeySaysWhichPhotoWasSaved() {
        assertEquals("…", darkroomNote(saving = false, saved = false, number = null, photos = null))
        assertEquals("0 photos", darkroomNote(saving = false, saved = false, number = null, photos = 0))
        assertEquals("1 photo", darkroomNote(saving = false, saved = false, number = null, photos = 1))
        assertEquals("014 saved", darkroomNote(saving = false, saved = true, number = 14, photos = 9))
        assertEquals("Saved", darkroomNote(saving = false, saved = true, number = null, photos = 9))
        assertEquals("Saving…", darkroomNote(saving = true, saved = true, number = 14, photos = 9))
    }

    @Test fun theWheelMovesInWholeStepsAndStopsAtItsEnds() {
        val range = -6..6
        assertEquals(0, wheelStep(0, 7f, 16f, range))
        assertEquals(1, wheelStep(0, 9f, 16f, range))
        assertEquals(-1, wheelStep(2, -48f, 16f, range))
        assertEquals(6, wheelStep(5, 500f, 16f, range))
        assertEquals(-6, wheelStep(5, -500f, 16f, range))
        assertEquals(0, wheelStep(0, 500f, 16f, 0..0))
    }

    @Test fun writesTheCompensationWithARealMinus() {
        assertEquals("0.0", evLabel(0f))
        assertEquals("0.0", evLabel(-.04f))
        assertEquals("+0.3", evLabel(1 / 3f))
        assertEquals("−0.7", evLabel(-2 / 3f))
        assertEquals("−1.0", evLabel(-1f))
        assertEquals("+2.0", evLabel(2f))
    }

    @Test fun roundsToTheShutterSpeedsOfCameras() {
        assertEquals("1/125", shutterLabel(8_000_000))
        assertEquals("1/125", shutterLabel(8_333_333)) // A 120th.
        assertEquals("1/4", shutterLabel(250_000_000))
        assertEquals("0.5 s", shutterLabel(500_000_000))
        assertEquals("1/16000", shutterLabel(10_000))
        assertEquals("1/16000", shutterLabel(0))
    }

    private companion object {
        /** That of an S23, like of most phones. */
        const val SENSOR = 4f / 3
    }
}
