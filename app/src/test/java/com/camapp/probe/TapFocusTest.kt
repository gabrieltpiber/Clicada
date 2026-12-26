package com.camapp.probe

import org.junit.Assert.*
import org.junit.Test

class TapFocusTest {
    private class Clock : Alarm {
        private var now = 0L
        private var due = 0L
        private var action: (() -> Unit)? = null

        override fun set(delayMillis: Long, action: () -> Unit) {
            due = now + delayMillis
            this.action = action
        }

        override fun cancel() { action = null }

        fun pass(millis: Long) {
            val end = now + millis
            while (true) {
                val next = action ?: break
                if (due > end) break
                now = due
                action = null
                next()
            }
            now = end
        }
    }

    private val clock = Clock()
    /** What the camera was pointed at, in order. Null is continuous focus. */
    private val aims = mutableListOf<SensorPoint?>()
    private val focus: TapFocus = TapFocus(clock) { aims.add(aimed()) }
    private val a = SensorPoint(.2f, .3f)
    private val b = SensorPoint(.7f, .6f)
    private var photos = 0

    private fun aimed() = focus.target
    private fun shoot() = focus.shoot { photos++ }
    private fun settle(point: SensorPoint) {
        focus.started(point)
        focus.frame(point, true)
    }

    @Test fun returnsToContinuousFocusAfterHoldingTheTap() {
        focus.tap(a)
        settle(a)
        clock.pass(TapFocus.HOLD_MILLIS - 1)
        assertEquals(listOf(a), aims)
        clock.pass(1)
        assertEquals(listOf(a, null), aims)
        clock.pass(60_000)
        assertEquals(listOf(a, null), aims)
    }

    @Test fun returnsToContinuousFocusIfTheCameraNeverSettles() {
        focus.tap(a)
        clock.pass(TapFocus.SETTLE_MILLIS + TapFocus.HOLD_MILLIS)
        assertEquals(listOf(a, null), aims)
    }

    @Test fun aNewTapReplacesTheOldOne() {
        focus.tap(a)
        settle(a)
        clock.pass(TapFocus.HOLD_MILLIS - 1)
        focus.tap(b)
        settle(b)
        clock.pass(TapFocus.HOLD_MILLIS - 1)
        assertEquals(listOf(a, b), aims)
        clock.pass(1)
        assertEquals(listOf(a, b, null), aims)
    }

    @Test fun changingExposureKeepsTheTapLonger() {
        focus.tap(a)
        settle(a)
        clock.pass(TapFocus.HOLD_MILLIS - 1)
        focus.hold()
        clock.pass(TapFocus.HOLD_MILLIS - 1)
        assertEquals(a, focus.target)
        clock.pass(1)
        assertNull(focus.target)
    }

    @Test fun shootsAtOnceInContinuousFocusAndOnAHeldTap() {
        shoot()
        assertEquals(1, photos)
        focus.shot()
        focus.tap(a)
        settle(a)
        shoot()
        assertEquals(2, photos)
    }

    @Test fun aPhotoWaitsForTheTapToSettle() {
        focus.tap(a)
        shoot()
        assertTrue(focus.shooting)
        focus.started(a)
        focus.frame(a, false)
        assertEquals(0, photos)
        focus.frame(a, true)
        assertEquals(1, photos)
        assertEquals(a, focus.target)
    }

    @Test fun aPhotoIsTakenEvenIfTheCameraNeverSettles() {
        focus.tap(a)
        shoot()
        clock.pass(TapFocus.SETTLE_MILLIS)
        assertEquals(1, photos)
    }

    @Test fun hurryingTakesAPhotoThatWaitsAndNoOther() {
        focus.hurry()
        focus.tap(a)
        focus.hurry()
        assertEquals(0, photos)
        shoot()
        repeat(2) { focus.hurry() }
        assertEquals(1, photos)
        assertTrue(focus.shooting)
        clock.pass(TapFocus.SETTLE_MILLIS)
        assertEquals(1, photos)
    }

    @Test fun framesOfAnEarlierTapDoNotSettleTheNext() {
        val again = a.copy()
        focus.tap(a)
        focus.started(a)
        focus.tap(again)
        shoot()
        focus.frame(again, true)
        focus.started(a)
        focus.frame(a, true)
        focus.frame(again, true)
        assertEquals(0, photos)
        focus.started(again)
        focus.frame(again, true)
        assertEquals(1, photos)
    }

    @Test fun holdsTheTapThroughAPhotoAndForTheFullTimeAfter() {
        focus.tap(a)
        settle(a)
        shoot()
        clock.pass(60_000)
        assertEquals(a, focus.target)
        focus.shot()
        clock.pass(TapFocus.HOLD_MILLIS - 1)
        assertEquals(a, focus.target)
        clock.pass(1)
        assertNull(focus.target)
    }

    @Test fun ignoresTapsDuringAPhoto() {
        assertTrue(focus.tap(a))
        shoot()
        assertFalse("while the photo waits for the camera to settle", focus.tap(b))
        settle(a)
        assertEquals(1, photos)
        assertFalse("while the photo is exposed", focus.tap(b))
        focus.shot()
        assertEquals(a, focus.target)
        assertEquals(listOf(a), aims)
    }

    @Test fun takesTapsAgainOnceThePhotoIsDelivered() {
        shoot()
        assertFalse(focus.tap(a))
        focus.shot()
        assertTrue(focus.tap(b))
        assertEquals(listOf(b), aims)
    }

    @Test fun oneShutterPressTakesOnePhoto() {
        focus.tap(a)
        shoot()
        shoot()
        settle(a)
        shoot()
        assertEquals(1, photos)
    }
}
