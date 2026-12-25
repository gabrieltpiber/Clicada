package com.camapp.probe.resources

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.PowerManager.OnThermalStatusChangedListener
import android.os.SystemClock

/** What [ResourceGate] needs from the phone. All of it is used, and calls back, on the main thread. */
internal interface Phone {
    /** One of PowerManager's THERMAL_STATUS values. */
    val thermalStatus: Int
    val lowMemory: Boolean

    /** Milliseconds on the clock that [postDelayed] runs by. */
    val uptime: Long

    fun watchHeat(listener: OnThermalStatusChangedListener)
    fun unwatchHeat(listener: OnThermalStatusChangedListener)
    fun watchMemory(callbacks: ComponentCallbacks2)
    fun unwatchMemory(callbacks: ComponentCallbacks2)
    fun postDelayed(task: Runnable, delay: Long)
    fun cancel(task: Runnable)
}

internal class AndroidPhone(private val context: Context) : Phone {
    private val power = context.getSystemService(PowerManager::class.java)
    private val activities = context.getSystemService(ActivityManager::class.java)
    private val executor = context.mainExecutor
    private val handler = Handler(Looper.getMainLooper())

    override val thermalStatus get() = power.currentThermalStatus
    override val lowMemory get() = ActivityManager.MemoryInfo().also(activities::getMemoryInfo).lowMemory
    override val uptime get() = SystemClock.uptimeMillis()

    override fun watchHeat(listener: OnThermalStatusChangedListener) =
        power.addThermalStatusListener(executor, listener)

    override fun unwatchHeat(listener: OnThermalStatusChangedListener) =
        power.removeThermalStatusListener(listener)

    override fun watchMemory(callbacks: ComponentCallbacks2) = context.registerComponentCallbacks(callbacks)

    override fun unwatchMemory(callbacks: ComponentCallbacks2) = context.unregisterComponentCallbacks(callbacks)

    override fun postDelayed(task: Runnable, delay: Long) {
        handler.postDelayed(task, delay)
    }

    override fun cancel(task: Runnable) = handler.removeCallbacks(task)
}
