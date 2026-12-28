package com.camapp.probe

import android.hardware.camera2.CameraMetadata.*
import org.junit.Assert.*
import org.junit.Test

class TapSupportTest {
    private val autofocus = intArrayOf(CONTROL_AF_MODE_OFF, CONTROL_AF_MODE_AUTO, CONTROL_AF_MODE_CONTINUOUS_PICTURE)
    private val fixedFocus = intArrayOf(CONTROL_AF_MODE_OFF)

    private fun support(afRegions: Int?, afModes: IntArray?, aeRegions: Int?) =
        tapSupport(afRegions, afModes, aeRegions, 4000, 3000)

    @Test fun offersOnlyWhatTheCameraCanDo() {
        assertEquals(TapSupport(true, true, 4000, 3000), support(1, autofocus, 1))
        assertEquals(TapSupport(true, false, 4000, 3000), support(1, autofocus, 0))
        assertEquals(TapSupport(false, true, 4000, 3000), support(0, autofocus, 1))
        assertEquals(TapSupport(false, true, 4000, 3000), support(1, fixedFocus, 1))
    }

    @Test fun offersNothingWithoutRegions() {
        assertNull(support(0, autofocus, 0))
        assertNull(support(1, fixedFocus, 0))
        assertNull(support(null, null, null))
    }

    @Test fun metersASquareAroundThePoint() {
        val camera = TapSupport(true, true, 4000, 3000)
        assertEquals(MeteringArea(1775, 1275, 450, 450), camera.area(SensorPoint(.5f, .5f), 1440, 1080))
        assertEquals(MeteringArea(775, 2025, 450, 450), camera.area(SensorPoint(.25f, .75f), 1440, 1080))
    }

    @Test fun keepsTheSquareWholeAtTheEdges() {
        val camera = TapSupport(true, true, 4000, 3000)
        assertEquals(MeteringArea(0, 0, 450, 450), camera.area(SensorPoint(0f, 0f), 1440, 1080))
        assertEquals(MeteringArea(3550, 2550, 450, 450), camera.area(SensorPoint(1f, 1f), 1440, 1080))
    }

    @Test fun staysInsideThePartOfTheArrayThePreviewShows() {
        // A 2:1 preview shows the middle 2000 rows, and a square one the middle 3000 columns.
        val camera = TapSupport(true, true, 4000, 3000)
        assertEquals(MeteringArea(0, 500, 300, 300), camera.area(SensorPoint(0f, 0f), 1600, 800))
        assertEquals(MeteringArea(3050, 1275, 450, 450), camera.area(SensorPoint(1f, .5f), 1000, 1000))
    }

    @Test fun settlesWhenFocusStopsAndExposureIsFound() {
        val camera = TapSupport(true, true, 4000, 3000)
        assertTrue(camera.settled(CONTROL_AF_STATE_FOCUSED_LOCKED, CONTROL_AE_STATE_CONVERGED))
        assertTrue(camera.settled(CONTROL_AF_STATE_NOT_FOCUSED_LOCKED, CONTROL_AE_STATE_FLASH_REQUIRED))
        assertFalse(camera.settled(CONTROL_AF_STATE_ACTIVE_SCAN, CONTROL_AE_STATE_CONVERGED))
        assertFalse(camera.settled(CONTROL_AF_STATE_FOCUSED_LOCKED, CONTROL_AE_STATE_SEARCHING))
    }

    /** Continuous focus can be sharp and still move on, unless a trigger has stopped it. */
    @Test fun theLensIsOnlyHeldOnceATriggerHasStoppedIt() {
        assertTrue(lensHeld(CONTROL_AF_STATE_FOCUSED_LOCKED))
        assertTrue(lensHeld(CONTROL_AF_STATE_NOT_FOCUSED_LOCKED))
        for (state in listOf(CONTROL_AF_STATE_INACTIVE, CONTROL_AF_STATE_PASSIVE_SCAN, CONTROL_AF_STATE_PASSIVE_FOCUSED,
            CONTROL_AF_STATE_PASSIVE_UNFOCUSED, CONTROL_AF_STATE_ACTIVE_SCAN, null)) assertFalse("$state", lensHeld(state))
    }

    @Test fun waitsOnlyForWhatTheCameraCanDo() {
        assertTrue(TapSupport(false, true, 4000, 3000).settled(null, CONTROL_AE_STATE_CONVERGED))
        assertTrue(TapSupport(true, false, 4000, 3000).settled(CONTROL_AF_STATE_FOCUSED_LOCKED, CONTROL_AE_STATE_SEARCHING))
    }
}
