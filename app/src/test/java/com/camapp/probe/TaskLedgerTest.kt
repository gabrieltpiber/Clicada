package com.camapp.probe

import com.camapp.probe.Negatives.Negative
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test

/** What runs here does so in the test's own thread, up to where it waits for the [answer]. */
class TaskLedgerTest {
    private val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
    private val first = Negative(File("CAM_1_1.dng"), modified = 1, size = 1)
    private val second = Negative(File("CAM_2_1.dng"), modified = 1, size = 1)
    private val answer = CompletableDeferred<String>()
    private var open: Negative? = first
    private val ledger = TaskLedger(scope) { open }

    @Test fun aTaskReportsWhereItBegan() {
        export(first)
        assertTrue(ledger.isBusy(first))
        open = second
        assertNull(ledger.status)
        answer.complete("Exported.")
        assertNull(ledger.status)
        open = first
        assertNotice("Exported.", failed = false)
        ledger.dismissNotice()
        assertNull(ledger.status)
    }

    @Test fun aBusyScreenTakesNoOtherTask() {
        export(first)
        ledger.perform(first, Task.SaveJpeg, { "" }) { throw AssertionError("Began") }
        assertEquals(Task.ExportOriginal, ledger.status)
        ledger.dismissNotice() // It isn't one.
        assertEquals(Task.ExportOriginal, ledger.status)
        answer.completeExceptionally(IOException("Full"))
        assertNotice("Failed: Full", failed = true)
    }

    @Test fun aDeletedPhotoHearsNothingOfItsTask() {
        export(first)
        ledger.forget(first)
        answer.complete("Exported.")
        assertNull(ledger.status)
    }

    @Test fun aCancelledTaskLeavesNothingBehind() {
        export(first)
        scope.cancel()
        assertNull(ledger.status)
    }

    @Test fun onlyThePhotoThatTheTroubleIsAboutTakesItBack() {
        ledger.reportTrouble("Lost its grain", about = first)
        ledger.clearTrouble(about = second)
        assertEquals("Lost its grain", ledger.trouble?.text)
        ledger.clearTrouble(about = first)
        assertNull(ledger.trouble)

        ledger.reportTrouble("Out of storage")
        ledger.clearTrouble(about = first)
        assertNotNull(ledger.trouble)
        ledger.clearTrouble()
        assertNull(ledger.trouble)
    }

    @Test fun onlyTheLastRequestForAPhotoIsAnswered() {
        val requests = LastRequests(scope)
        val answers = mutableListOf<String>()
        val replies = List(4) { CompletableDeferred<String>() }
        requests.ask(first, { replies[0].await() }) { answers += it }
        requests.ask(first, { replies[1].await() }) { answers += it }
        requests.ask(second, { replies[2].await() }) { answers += it }
        replies[1].complete("last")
        replies[0].complete("replaced")
        requests.forget(second)
        replies[2].complete("forgotten")
        requests.ask(second, { replies[3].await() }) { answers += it }
        scope.cancel() // Which doesn't stop what has begun.
        replies[3].complete("finished")
        assertEquals(listOf("last", "finished"), answers)
    }

    private fun export(negative: Negative) =
        ledger.perform(negative, Task.ExportOriginal, { "Failed: ${it.message}" }) { answer.await() }

    private fun assertNotice(text: String, failed: Boolean) {
        val notice = ledger.status as Notice
        assertEquals(text to failed, notice.text to notice.failed)
    }
}
