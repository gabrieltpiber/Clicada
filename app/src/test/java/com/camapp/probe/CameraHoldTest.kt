package com.camapp.probe

import com.camapp.probe.resources.Heat
import com.camapp.probe.resources.ResourceState
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraHoldTest {
    private val cool = ResourceState(visible = true)
    private val critical = cool.copy(heat = Heat.CameraHeld)

    @Test fun onlyCriticalHeatClosesTheCamera() {
        for (heat in Heat.entries - Heat.CameraHeld) {
            assertEquals(CameraHold.Open, CameraHold.Open.next(cool.copy(heat = heat), shooting = false))
        }
        assertEquals(CameraHold.Open, CameraHold.Open.next(ResourceState(), shooting = false))
        assertEquals(CameraHold.Cooling, CameraHold.Open.next(critical, shooting = false))
    }

    @Test fun finishesThePhotoThatIsBeingTaken() {
        val shooting = CameraHold.Open.next(critical, shooting = true)
        assertEquals(CameraHold.Open, shooting)
        assertEquals(CameraHold.Cooling, shooting.next(critical, shooting = false))
        // Heat that has passed by then closes nothing.
        assertEquals(CameraHold.Open, shooting.next(cool, shooting = false))
    }

    @Test fun waitsForTheUserOnceThePhoneHasCooled() {
        val ready = CameraHold.Cooling.next(cool, shooting = false)
        assertEquals(CameraHold.ReadyToReopen, ready)
        assertEquals(CameraHold.ReadyToReopen, ready.next(cool, shooting = false))
        assertEquals(CameraHold.Open, ready.reopen())
    }

    @Test fun staysClosedUntilTheHoldClearsOnScreen() {
        assertEquals(CameraHold.Cooling, CameraHold.Cooling.next(critical, shooting = false))
        assertEquals(CameraHold.Cooling, CameraHold.Cooling.next(cool.copy(visible = false), shooting = false))
        assertEquals(CameraHold.Cooling, CameraHold.Cooling.reopen())
        assertEquals(CameraHold.Cooling, CameraHold.ReadyToReopen.next(critical, shooting = false))
    }
}
