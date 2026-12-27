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

    /** What the camera was told about holding still, in order. */
    private val holds = mutableListOf<Boolean>()
    private val lockable: TapFocus = TapFocus(clock, { holds.add(held()) }) { aims.add(pointed()) }
    private fun held() = lockable.steady
    private fun pointed() = lockable.target
    private fun settleLockable(point: SensorPoint) {
        lockable.started(point)
        lockable.frame(point, true)
    }

    @Test fun aLockKeepsTheTapUntilItIsReleased() {
        lockable.tap(a)
        settleLockable(a)
        lockable.setLocked(true)
        clock.pass(60_000)
        lockable.hold() // As after a change of exposure.
        clock.pass(60_000)
        assertEquals(a, lockable.target)
        lockable.setLocked(false)
        clock.pass(TapFocus.HOLD_MILLIS - 1)
        assertEquals(a, lockable.target)
        clock.pass(1)
        assertEquals(listOf(a, null), aims)
        assertEquals(listOf(true, false), holds)
    }

    @Test fun ignoresTapsWhileLocked() {
        lockable.setLocked(true)
        assertFalse(lockable.tap(a))
        assertNull(lockable.target)
        assertTrue(aims.isEmpty())
        lockable.setLocked(false)
        assertTrue(lockable.tap(b))
    }

    @Test fun aTapSettlesBeforeTheLockHolds() {
        lockable.tap(a)
        lockable.setLocked(true)
        assertFalse(lockable.steady)
        assertTrue(holds.isEmpty())
        settleLockable(a)
        assertTrue(lockable.steady)
        assertEquals(listOf(true), holds)
        clock.pass(60_000)
        assertEquals(a, lockable.target)
    }

    @Test fun aLockReleasedBeforeTheTapSettlesNeverHolds() {
        lockable.tap(a)
        lockable.setLocked(true)
        lockable.setLocked(false)
        settleLockable(a)
        assertTrue(holds.isEmpty())
        clock.pass(TapFocus.HOLD_MILLIS)
        assertEquals(listOf(a, null), aims)
    }

    @Test fun aLockHoldsThroughPhotos() {
        lockable.tap(a)
        lockable.setLocked(true)
        repeat(2) {
            lockable.shoot { photos++ }
            settleLockable(a)
            lockable.shot()
            clock.pass(60_000)
        }
        assertEquals(2, photos)
        assertEquals(a, lockable.target)
        assertEquals(listOf(true), holds)
    }

    @Test fun lockingTwiceTellsTheCameraOnce() {
        repeat(2) { lockable.setLocked(true) }
        assertEquals(listOf(true), holds)
    }

    /** What the lens was asked to stop for, in order. */
    private val stops = mutableListOf<LensStop>()

    /** On a camera whose lens has to be stopped for each lock, as it stays in continuous focus even after a tap. */
    private val moving: TapFocus = TapFocus(clock, { stopLens() }) { aims.add(followed()) }
    private fun followed() = moving.target
    private fun stopLens() {
        holds.add(moving.steady)
        if (moving.steady) stops.add(moving.awaitLens())
    }
    private fun shootMoving() = moving.shoot { photos++ }

    @Test fun aPhotoWaitsForTheLensToStopAtALock() {
        moving.setLocked(true)
        assertTrue("exposure holds at once", moving.steady)
        shootMoving()
        assertTrue(moving.shooting)
        moving.started(stops.single())
        moving.lens(false)
        assertEquals(0, photos)
        moving.lens(true)
        assertEquals(1, photos)
        // Once it has stopped, it stays there.
        moving.shot()
        shootMoving()
        assertEquals(2, photos)
        assertEquals(listOf(true), holds)
    }

    @Test fun shootsAtOnceIfTheLensHasStoppedByThen() {
        moving.setLocked(true)
        moving.started(stops.single())
        moving.lens(true)
        assertEquals(0, photos)
        shootMoving()
        assertEquals(1, photos)
    }

    @Test fun aPhotoIsTakenEvenIfTheLensNeverStops() {
        moving.setLocked(true)
        shootMoving()
        clock.pass(TapFocus.SETTLE_MILLIS - 1)
        assertEquals(0, photos)
        clock.pass(1)
        assertEquals(1, photos)
        assertTrue(moving.locked)
        moving.shot()
        shootMoving()
        assertEquals("without another wait", 2, photos)
    }

    @Test fun framesOfAnEarlierLockDoNotStopTheNext() {
        moving.setLocked(true)
        moving.started(stops[0])
        moving.setLocked(false)
        moving.setLocked(true)
        shootMoving()
        moving.started(stops[0])
        moving.lens(true)
        assertEquals(0, photos)
        moving.started(stops[1])
        moving.lens(true)
        assertEquals(1, photos)
        assertEquals(listOf(true, false, true), holds)
    }

    @Test fun lettingGoOfTheLensTakesAPhotoThatWaitsForIt() {
        moving.setLocked(true)
        shootMoving()
        moving.setLocked(false)
        assertEquals(1, photos)
        assertFalse(moving.steady)
        moving.started(stops.single())
        moving.lens(true)
        clock.pass(60_000)
        assertEquals(1, photos)
    }

    @Test fun hurryingDoesNotWaitForTheLensEither() {
        moving.setLocked(true)
        shootMoving()
        moving.hurry()
        assertEquals(1, photos)
        moving.shot()
        moving.setLocked(false)
        // Here the tap comes first, and the lock after it.
        moving.tap(a)
        moving.setLocked(true)
        shootMoving()
        moving.hurry()
        assertEquals(2, photos)
        clock.pass(60_000)
        assertEquals(2, photos)
    }

    /** As on a camera that can meter at a point, but not focus there. */
    @Test fun aPhotoWaitsForTheTapAndThenForTheLens() {
        moving.tap(a)
        moving.setLocked(true)
        shootMoving()
        assertTrue(stops.isEmpty())
        moving.started(a)
        moving.frame(a, true)
        assertEquals(0, photos)
        moving.started(stops.single())
        moving.lens(true)
        assertEquals(1, photos)
        moving.shot()
        clock.pass(60_000)
        assertEquals(a, moving.target)
        assertEquals(1, stops.size)
        // The tap is kept for a while after the lock, as it always is.
        moving.setLocked(false)
        clock.pass(TapFocus.HOLD_MILLIS)
        assertEquals(listOf(a, null), aims)
    }
}
