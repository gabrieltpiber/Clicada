package com.camapp.probe.resources

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.PowerManager.OnThermalStatusChangedListener
import android.os.PowerManager.THERMAL_STATUS_CRITICAL
import android.os.PowerManager.THERMAL_STATUS_LIGHT
import android.os.PowerManager.THERMAL_STATUS_MODERATE
import android.os.PowerManager.THERMAL_STATUS_SEVERE
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal const val SAMPLE_MS = 5_000L
internal const val COOLING_MS = 60_000L

/** What heat rules out, from least to most. Each one includes those before it. */
internal enum class Heat {
    Normal,

    /** Everything still runs, but a render should yield more often. */
    Warm,

    /** No development until the phone has cooled. */
    DevelopmentHeld,

    /** No camera either. */
    CameraHeld,
}

/**
 * What the phone allows now. Nothing is allowed while [visible] is false, but [heat] and [lowMemory]
 * keep their last values. A pause by the user is not in here, as it has to outlive all of this.
 */
internal data class ResourceState(
    val visible: Boolean = false,
    val heat: Heat = Heat.Normal,
    val lowMemory: Boolean = false,
) {
    val canDevelop get() = visible && !lowMemory && heat < Heat.DevelopmentHeld
    val canUseCamera get() = visible && heat < Heat.CameraHeld
    val shouldYield get() = heat == Heat.Warm
}

/**
 * Watches heat and memory while the app is visible, and only then. A hold for heat lasts until the
 * phone has been at light or better for [COOLING_MS] in a row, all of it visible.
 *
 * Belongs to a ViewModel, so a hold survives rotation. Call everything on the main thread. [state]
 * can be read from any.
 */
internal class ResourceGate(private val phone: Phone) : AutoCloseable {
    constructor(context: Context) : this(AndroidPhone(context.applicationContext))

    private val published = MutableStateFlow(ResourceState())
    val state: StateFlow<ResourceState> = published.asStateFlow()

    /** There is one for each visible period, and none in between. */
    private var watcher: Watcher? = null
    private var coolSince: Long? = null
    private var closed = false
    private val sample = Runnable { refresh() }

    /** Call when the app comes to the foreground or leaves it. Repeating the same value does nothing. */
    fun setVisible(visible: Boolean) {
        if (!visible) return hide()
        if (closed || watcher != null) return
        val started = Watcher()
        phone.watchHeat(started)
        phone.watchMemory(started)
        watcher = started
        refresh()
    }

    /** Samples now. Call right before each job. */
    fun refresh(): ResourceState {
        if (watcher != null) observe(phone.thermalStatus)
        return state.value
    }

    /** Stops watching for good. */
    override fun close() {
        closed = true
        hide()
    }

    private fun hide() {
        val stopped = watcher ?: return
        watcher = null
        phone.unwatchHeat(stopped)
        phone.unwatchMemory(stopped)
        phone.cancel(sample)
        coolSince = null
        published.value = state.value.copy(visible = false)
    }

    /** Publishes last, as a collector may run right away and call back in here. */
    private fun observe(status: Int) {
        val now = phone.uptime
        val since = if (status <= THERMAL_STATUS_LIGHT) coolSince ?: now else null
        coolSince = since
        val cooled = since != null && now - since >= COOLING_MS
        val before = state.value.heat
        val held = before >= Heat.DevelopmentHeld && !cooled
        phone.cancel(sample)
        phone.postDelayed(sample, SAMPLE_MS)
        published.value = ResourceState(
            visible = true,
            heat = if (held) maxOf(before, heatOf(status)) else heatOf(status),
            lowMemory = phone.lowMemory,
        )
    }

    /** Ignores a callback that was already on its way when its visible period ended. */
    private inner class Watcher : OnThermalStatusChangedListener, ComponentCallbacks2 {
        override fun onThermalStatusChanged(status: Int) {
            if (watcher === this) observe(status)
        }

        /** Looks for itself at every level, as Android 14 and later no longer send the most urgent ones. */
        override fun onTrimMemory(level: Int) {
            if (watcher === this) refresh()
        }

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() {
            if (watcher === this) refresh()
        }

        override fun onConfigurationChanged(newConfig: Configuration) = Unit
    }
}

private fun heatOf(status: Int) = when {
    status >= THERMAL_STATUS_CRITICAL -> Heat.CameraHeld
    status >= THERMAL_STATUS_SEVERE -> Heat.DevelopmentHeld
    status >= THERMAL_STATUS_MODERATE -> Heat.Warm
    else -> Heat.Normal
}
