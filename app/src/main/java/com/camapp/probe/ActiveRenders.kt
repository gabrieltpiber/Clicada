package com.camapp.probe

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Knows whether any render is running. Can be used from any thread. */
internal class ActiveRenders {
    private var count = 0
    private val running = MutableStateFlow(false)

    /** Whether at least one [track] is under way. */
    val any: StateFlow<Boolean> = running.asStateFlow()

    /** Counts [render] from its start until it ends in any way. That may suspend, as this is inline. */
    inline fun <T> track(render: () -> T): T {
        change(1)
        try {
            return render()
        } finally {
            change(-1)
        }
    }

    /** Only for [track]. The flow changes under the lock too, or an older value could come last. */
    private fun change(by: Int) = synchronized(this) {
        count += by
        running.value = count > 0
    }
}
