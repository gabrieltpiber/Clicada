package com.camapp.probe

import org.junit.Assert.*
import org.junit.Test

class PreviewFrameTest {
    /** The S23's rear sensor: a landscape buffer that turns 90° clockwise to stand upright. */
    private fun phone(viewWidth: Int, viewHeight: Int, displayRotation: Int) =
        PreviewFrame(viewWidth, viewHeight, 1440, 1080, 90, displayRotation)

    private fun assertPoint(x: Float, y: Float, point: SensorPoint?) {
        requireNotNull(point)
        assertEquals(x, point.x, 1e-4f)
        assertEquals(y, point.y, 1e-4f)
    }

    @Test fun fitsThePictureInsideTheView() {
        val tall = phone(1080, 1800, 0)
        assertEquals(1080f, tall.width, .01f)
        assertEquals(1440f, tall.height, .01f)
        val wide = phone(2000, 1080, 90)
        assertEquals(1440f, wide.width, .01f)
        assertEquals(1080f, wide.height, .01f)
    }

    @Test fun ignoresTheBars() {
        val tall = phone(1080, 1800, 0)
        assertNull(tall.sensorPoint(540f, 179f))
        assertNotNull(tall.sensorPoint(540f, 181f))
        assertNotNull(tall.sensorPoint(540f, 1619f))
        assertNull(tall.sensorPoint(540f, 1621f))
        val wide = phone(2000, 1080, 90)
        assertNull(wide.sensorPoint(279f, 540f))
        assertNotNull(wide.sensorPoint(281f, 540f))
        assertNull(wide.sensorPoint(1721f, 540f))
    }

    @Test fun findsTheSensorPointInEveryDisplayRotation() {
        // Each tap is a quarter in from the left and an eighth down from the top of the picture.
        assertPoint(.125f, .75f, phone(1080, 1800, 0).sensorPoint(270f, 360f))
        assertPoint(.25f, .125f, phone(2000, 1080, 90).sensorPoint(640f, 135f))
        assertPoint(.875f, .25f, phone(1080, 1800, 180).sensorPoint(270f, 360f))
        assertPoint(.75f, .875f, phone(2000, 1080, 270).sensorPoint(640f, 135f))
    }

    @Test fun findsTheSensorPointOnSensorsMountedOtherwise() {
        assertPoint(.25f, .125f, PreviewFrame(1440, 1080, 1440, 1080, 0, 0).sensorPoint(360f, 135f))
        assertPoint(.875f, .25f, PreviewFrame(1080, 1440, 1440, 1080, 270, 0).sensorPoint(270f, 180f))
    }
}
