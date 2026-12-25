package com.camapp.probe.resources

import android.content.ComponentCallbacks2
import android.os.PowerManager.OnThermalStatusChangedListener
import android.os.PowerManager.THERMAL_STATUS_CRITICAL
import android.os.PowerManager.THERMAL_STATUS_EMERGENCY
import android.os.PowerManager.THERMAL_STATUS_LIGHT
import android.os.PowerManager.THERMAL_STATUS_MODERATE
import android.os.PowerManager.THERMAL_STATUS_NONE
import android.os.PowerManager.THERMAL_STATUS_SEVERE
import android.os.PowerManager.THERMAL_STATUS_SHUTDOWN
import org.junit.Assert.*
import org.junit.Test

class ResourceGateTest {
    private val phone = FakePhone()
    private val gate = ResourceGate(phone)
    private val now get() = gate.state.value

    @Test fun allowsNothingAndWatchesNothingUntilVisible() {
        assertFalse(now.canDevelop)
        assertFalse(now.canUseCamera)
        assertFalse(gate.refresh().visible)
        phone.assertIdle()
    }

    @Test fun knowsTheHeatAndMemoryAsSoonAsItIsVisible() {
        phone.thermalStatus = THERMAL_STATUS_SEVERE
        phone.lowMemory = true

        gate.setVisible(true)

        assertEquals(ResourceState(visible = true, Heat.DevelopmentHeld, lowMemory = true), now)
    }

    @Test fun gatesDevelopmentBeforeTheCamera() {
        gate.setVisible(true)
        val expected = listOf(
            THERMAL_STATUS_NONE to Heat.Normal,
            THERMAL_STATUS_LIGHT to Heat.Normal,
            THERMAL_STATUS_MODERATE to Heat.Warm,
            THERMAL_STATUS_SEVERE to Heat.DevelopmentHeld,
            THERMAL_STATUS_CRITICAL to Heat.CameraHeld,
            THERMAL_STATUS_EMERGENCY to Heat.CameraHeld,
            THERMAL_STATUS_SHUTDOWN to Heat.CameraHeld,
        )
        for ((status, heat) in expected) {
            phone.changeHeat(status)

            assertEquals("Status $status", heat, now.heat)
            assertEquals("Status $status", status < THERMAL_STATUS_SEVERE, now.canDevelop)
            assertEquals("Status $status", status < THERMAL_STATUS_CRITICAL, now.canUseCamera)
            assertEquals("Status $status", status == THERMAL_STATUS_MODERATE, now.shouldYield)
        }
    }

    @Test fun recoversFromModerateHeatAtOnce() {
        gate.setVisible(true)
        phone.changeHeat(THERMAL_STATUS_MODERATE)
        phone.changeHeat(THERMAL_STATUS_LIGHT)

        assertEquals(Heat.Normal, now.heat)
    }

    @Test fun holdsDevelopmentUntilCoolForAMinute() {
        gate.setVisible(true)
        phone.changeHeat(THERMAL_STATUS_SEVERE)
        phone.advance(COOLING_MS)
        phone.changeHeat(THERMAL_STATUS_LIGHT)

        phone.advance(COOLING_MS - 1)
        assertFalse(now.canDevelop)
        assertTrue(now.canUseCamera)

        phone.advance(1)
        assertTrue(now.canDevelop)
    }

    @Test fun moderateHeatStartsTheMinuteOver() {
        gate.setVisible(true)
        phone.changeHeat(THERMAL_STATUS_SEVERE)
        phone.changeHeat(THERMAL_STATUS_LIGHT)
        phone.advance(COOLING_MS - 1)
        phone.changeHeat(THERMAL_STATUS_MODERATE)
        phone.advance(COOLING_MS)
        assertEquals(Heat.DevelopmentHeld, now.heat)

        phone.changeHeat(THERMAL_STATUS_NONE)
        phone.advance(COOLING_MS - 1)
        assertEquals(Heat.DevelopmentHeld, now.heat)

        phone.advance(1)
        assertEquals(Heat.Normal, now.heat)
    }

    @Test fun criticalHeatHoldsTheCameraWhileMerelySevere() {
        gate.setVisible(true)
        phone.changeHeat(THERMAL_STATUS_CRITICAL)
        phone.changeHeat(THERMAL_STATUS_SEVERE)
        phone.advance(COOLING_MS)
        assertFalse(now.canUseCamera)

        phone.changeHeat(THERMAL_STATUS_LIGHT)
        phone.advance(COOLING_MS)
        assertTrue(now.canUseCamera)
        assertTrue(now.canDevelop)
    }

    @Test fun hidingKeepsTheHoldAndStartsTheMinuteOver() {
        gate.setVisible(true)
        phone.changeHeat(THERMAL_STATUS_CRITICAL)
        phone.changeHeat(THERMAL_STATUS_NONE)
        phone.advance(COOLING_MS - 1)
        gate.setVisible(false)
        assertEquals(Heat.CameraHeld, now.heat)
        phone.advance(10 * COOLING_MS)

        gate.setVisible(true)
        assertFalse(now.canUseCamera)
        phone.advance(COOLING_MS - 1)
        assertFalse(now.canUseCamera)

        phone.advance(1)
        assertTrue(now.canUseCamera)
    }

    /** Rotation can report the app visible again without it ever having been hidden. */
    @Test fun repeatingVisibleNeitherWatchesTwiceNorStartsTheMinuteOver() {
        gate.setVisible(true)
        phone.changeHeat(THERMAL_STATUS_SEVERE)
        phone.changeHeat(THERMAL_STATUS_NONE)
        phone.advance(COOLING_MS / 2)

        gate.setVisible(true)

        assertEquals(1, phone.listeners.size)
        assertEquals(1, phone.memoryCallbacks.size)
        phone.advance(COOLING_MS / 2)
        assertTrue(now.canDevelop)
    }

    @Test fun noticesLowMemoryAndRecoveryPeriodically() {
        gate.setVisible(true)
        phone.lowMemory = true
        phone.advance(SAMPLE_MS)
        assertFalse(now.canDevelop)
        assertTrue(now.canUseCamera)

        phone.lowMemory = false
        phone.advance(SAMPLE_MS)
        assertTrue(now.canDevelop)
    }

    @Test fun refreshingSeesPressureRightAway() {
        gate.setVisible(true)
        phone.lowMemory = true

        assertFalse(gate.refresh().canDevelop)

        phone.lowMemory = false
        phone.thermalStatus = THERMAL_STATUS_SEVERE // Its callback is still on the way.
        assertEquals(Heat.DevelopmentHeld, gate.refresh().heat)
    }

    @Suppress("DEPRECATION") // Older phones still send these.
    @Test fun looksAtTheMemoryAsSoonAsAndroidWantsSomeBack() {
        val signals = listOf<(ComponentCallbacks2) -> Unit>(
            { it.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) },
            { it.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) },
            { it.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) },
            { it.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE) },
            { it.onLowMemory() },
        )
        gate.setVisible(true)
        for (signal in signals) {
            phone.lowMemory = true
            signal(phone.memoryCallbacks.single())
            assertFalse(now.canDevelop)

            phone.lowMemory = false
            phone.advance(SAMPLE_MS)
            assertTrue(now.canDevelop)
        }

        // The signal alone holds nothing up while there is enough.
        phone.memoryCallbacks.single().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertTrue(now.canDevelop)
    }

    /** However often a job asks, the minute still ends on time. */
    @Test fun refreshingDoesNotDisturbTheMinute() {
        gate.setVisible(true)
        phone.changeHeat(THERMAL_STATUS_SEVERE)
        phone.changeHeat(THERMAL_STATUS_NONE)
        repeat(59) {
            phone.advance(COOLING_MS / 60)
            assertFalse(gate.refresh().canDevelop)
        }
        phone.advance(COOLING_MS / 60)

        assertTrue(gate.refresh().canDevelop)
    }

    @Test fun hidingStopsEverything() {
        gate.setVisible(true)
        phone.advance(SAMPLE_MS)

        gate.setVisible(false)
        gate.setVisible(false)

        assertFalse(now.canDevelop)
        assertFalse(now.canUseCamera)
        phone.assertIdle()
    }

    @Test fun ignoresCallbacksFromAnEarlierVisiblePeriod() {
        gate.setVisible(true)
        val late = phone.listeners.single()
        val lateMemory = phone.memoryCallbacks.single()
        gate.setVisible(false)

        late.onThermalStatusChanged(THERMAL_STATUS_CRITICAL)
        lateMemory.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertEquals(ResourceState(visible = false), now)
        phone.assertIdle()

        gate.setVisible(true)
        phone.lowMemory = true
        late.onThermalStatusChanged(THERMAL_STATUS_CRITICAL)
        lateMemory.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertEquals(ResourceState(visible = true), now)
    }

    @Test fun staysClosed() {
        gate.setVisible(true)
        val late = phone.listeners.single()
        val lateMemory = phone.memoryCallbacks.single()

        gate.close()
        gate.close()
        gate.setVisible(true)
        gate.refresh()
        late.onThermalStatusChanged(THERMAL_STATUS_NONE)
        lateMemory.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)

        assertFalse(now.visible)
        phone.assertIdle()
    }

    private class FakePhone : Phone {
        override var thermalStatus = THERMAL_STATUS_NONE
        override var lowMemory = false
        override var uptime = 0L
            private set
        val listeners = mutableListOf<OnThermalStatusChangedListener>()
        val memoryCallbacks = mutableListOf<ComponentCallbacks2>()
        private var task: Runnable? = null
        private var due = 0L

        // Android refuses both a second registration and removing what isn't registered.
        override fun watchHeat(listener: OnThermalStatusChangedListener) {
            check(listener !in listeners)
            listeners += listener
        }

        override fun unwatchHeat(listener: OnThermalStatusChangedListener) = check(listeners.remove(listener))

        // Android would call back twice after a second registration.
        override fun watchMemory(callbacks: ComponentCallbacks2) {
            check(callbacks !in memoryCallbacks)
            memoryCallbacks += callbacks
        }

        override fun unwatchMemory(callbacks: ComponentCallbacks2) = check(memoryCallbacks.remove(callbacks))

        override fun postDelayed(task: Runnable, delay: Long) {
            check(this.task == null) { "Two samples are waiting." }
            this.task = task
            due = uptime + delay
        }

        override fun cancel(task: Runnable) {
            if (this.task === task) this.task = null
        }

        fun changeHeat(status: Int) {
            thermalStatus = status
            listeners.toList().forEach { it.onThermalStatusChanged(status) }
        }

        fun advance(millis: Long) {
            val end = uptime + millis
            while (true) {
                val next = task?.takeIf { due <= end } ?: break
                uptime = due
                task = null
                next.run()
            }
            uptime = end
        }

        fun assertIdle() {
            assertEquals(emptyList<OnThermalStatusChangedListener>(), listeners)
            assertEquals(emptyList<ComponentCallbacks2>(), memoryCallbacks)
            assertNull(task)
        }
    }
}
