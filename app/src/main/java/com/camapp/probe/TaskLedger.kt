package com.camapp.probe

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.camapp.probe.Negatives.Negative
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * What the darkroom's screens are doing for the user, and how that went. Each screen goes by its photo, or by
 * null for the roll, and [openScreen] tells which one is open. A task that finishes after its screen was left
 * reports there, not on whatever screen is open by then.
 *
 * Call everything on the main thread, which is also where [scope] has to be.
 */
internal class TaskLedger(private val scope: CoroutineScope, private val openScreen: () -> Negative?) {
    private var statuses by mutableStateOf(emptyMap<Negative?, Status>())

    /** The status of the open screen. */
    val status: Status? get() = statuses[openScreen()]

    /**
     * What storage got in the way of, for the roll to show. It stands beside [status], where a running task or
     * its result would hide it, until the user tries again or leaves the roll.
     */
    var trouble by mutableStateOf<Notice?>(null)
        private set

    /** The closed photo that the [trouble] is about, if it is about one. */
    private var troubled: Negative? = null

    fun isBusy(screen: Negative?): Boolean = statuses[screen] is Task

    /** Runs [work] unless [origin] is already busy, then reports the message it returns there. */
    fun perform(origin: Negative?, task: Task, failure: (Exception) -> String, work: suspend () -> String) {
        if (isBusy(origin)) return
        statuses += origin to task
        scope.launch {
            val notice = try {
                Notice(work())
            } catch (e: CancellationException) {
                statuses -= origin
                throw e
            } catch (e: Exception) {
                Notice(failure(e), failed = true)
            }
            // Without its task, the photo has been deleted in the meantime, and nobody would see this.
            if (statuses[origin] == task) statuses += origin to notice
        }
    }

    /** Says on the open screen why something can't be done there. */
    fun refuse(reason: String) {
        statuses += openScreen() to Notice(reason, failed = true)
    }

    /** Clears the open screen. A running task stays, so its result is there on return. */
    fun dismissNotice() {
        if (status is Notice) statuses -= openScreen()
    }

    /** Drops the status of a photo that has been deleted, even that of a task. */
    fun forget(deleted: Negative) {
        statuses -= deleted
    }

    /** Tells the user on the roll, now or once they are back there. What is [about] a photo ends once it is opened again. */
    fun reportTrouble(text: String, about: Negative? = null) {
        trouble = Notice(text, failed = true)
        troubled = about
    }

    fun clearTrouble() {
        trouble = null
        troubled = null
    }

    /** Takes back what the roll says [about] a photo. */
    fun clearTrouble(about: Negative) {
        if (troubled == about) clearTrouble()
    }
}
