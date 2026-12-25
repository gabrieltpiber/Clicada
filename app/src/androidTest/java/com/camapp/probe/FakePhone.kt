package com.camapp.probe

import android.content.ComponentCallbacks2
import android.os.PowerManager.OnThermalStatusChangedListener
import android.os.PowerManager.THERMAL_STATUS_NONE
import com.camapp.probe.resources.Phone

/** Has no clock of its own. The gate samples it only when a test says so. */
internal class FakePhone : Phone {
    override var thermalStatus = THERMAL_STATUS_NONE
    override var lowMemory = false
        get() {
            onMemoryCheck()
            return field
        }
    override var uptime = 0L

    /** Runs before each answer, in the middle of whatever the gate was asked. */
    var onMemoryCheck: () -> Unit = {}

    private val heatWatchers = mutableSetOf<OnThermalStatusChangedListener>()
    private val memoryWatchers = mutableSetOf<ComponentCallbacks2>()

    /** How many still watch the heat, and how many the memory. */
    val watchers get() = heatWatchers.size to memoryWatchers.size

    override fun watchHeat(listener: OnThermalStatusChangedListener) {
        heatWatchers += listener
    }

    override fun unwatchHeat(listener: OnThermalStatusChangedListener) {
        heatWatchers -= listener
    }

    override fun watchMemory(callbacks: ComponentCallbacks2) {
        memoryWatchers += callbacks
    }

    override fun unwatchMemory(callbacks: ComponentCallbacks2) {
        memoryWatchers -= callbacks
    }

    override fun postDelayed(task: Runnable, delay: Long) = Unit
    override fun cancel(task: Runnable) = Unit
}
