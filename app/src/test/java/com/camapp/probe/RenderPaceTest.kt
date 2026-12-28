package com.camapp.probe

import com.camapp.probe.resources.Heat
import com.camapp.probe.resources.ResourceState
import java.util.concurrent.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class RenderPaceTest {
    private val phone = MutableStateFlow(ResourceState(visible = true))

    @Test fun takesFewerThreadsOnAWarmPhone() {
        assertEquals(5, EditorPace(phone, {}).threads)
        heat(Heat.Warm)
        assertEquals(3, EditorPace(phone, {}).threads)
    }

    @Test fun theQueueTakesFewerThreadsOnAWarmPhoneOrBesideTheCamera() {
        assertEquals(5, phone.value.queueThreads(cameraOpen = false))
        assertEquals(3, phone.value.queueThreads(cameraOpen = true))
        for (heat in Heat.entries - Heat.Normal) {
            heat(heat)
            for (open in listOf(false, true)) assertEquals("$heat", 3, phone.value.queueThreads(open))
        }
    }

    @Test fun stopsOnceThePhoneIsTooWarm() {
        val pace = EditorPace(phone, {})
        heat(Heat.Warm)
        pace.checkActive()
        for (heat in listOf(Heat.DevelopmentHeld, Heat.CameraHeld)) {
            heat(heat)
            assertThrows(TooWarmException::class.java) { pace.checkActive() }
            assertThrows(TooWarmException::class.java) { EditorPace(phone, {}) }
        }
    }

    @Test fun aRenderThatNobodyWantsIsNotBlamedOnTheHeat() {
        var wanted = true
        val pace = EditorPace(phone, { if (!wanted) throw CancellationException() })
        pace.checkActive()
        wanted = false
        heat(Heat.DevelopmentHeld)
        assertThrows(CancellationException::class.java) { pace.checkActive() }
    }

    @Test fun restsBetweenBandsOnlyWhileThePhoneIsWarm() {
        val events = mutableListOf<String>()
        val pace = EditorPace(
            phone,
            ensureActive = {},
            report = { done, total -> events += "$done of $total" },
            sleep = { events += "rest $it" },
        )
        for (done in 1..3) pace.onProgress(done, 3)
        assertEquals(listOf("1 of 3", "2 of 3", "3 of 3"), events)

        events.clear()
        heat(Heat.Warm)
        for (done in 1..3) pace.onProgress(done, 3)
        // There is nothing left to rest for after the last one.
        assertEquals(listOf("1 of 3", "rest 25", "2 of 3", "rest 25", "3 of 3"), events)
    }

    @Test fun anInterruptedRestLeavesItToTheNextCheckToStop() {
        heat(Heat.Warm)
        var wanted = true
        val pace = EditorPace(
            phone,
            ensureActive = { if (!wanted) throw CancellationException() },
            sleep = { throw InterruptedException() },
        )
        pace.onProgress(1, 3)
        assertTrue("Nobody else hears of it", Thread.interrupted()) // Also clears it for the next test.
        pace.checkActive()
        wanted = false
        assertThrows(CancellationException::class.java) { pace.checkActive() }
    }

    @Test fun roundsDownSoThatOnlyAFinishedRenderSaysSo() {
        assertEquals(99, RenderProgressState(done = 199, total = 200).percent)
        assertEquals(100, RenderProgressState(done = 200, total = 200).percent)
        assertEquals(.25f, RenderProgressState(done = 1, total = 4).fraction, 0f)
    }

    private fun heat(heat: Heat) {
        phone.value = phone.value.copy(heat = heat)
    }
}
