package com.camapp.probe

import org.junit.Assert.*
import org.junit.Test

class ShotTest {
    private class Frame : AutoCloseable {
        var closes = 0
        override fun close() { closes++ }
    }

    @Test fun acceptsBothOrdersAndTransfersOwnershipOnce() {
        for (imageFirst in listOf(true, false)) {
            val frame = Frame()
            val late = Frame()
            val saved = mutableListOf<String>()
            val shot = Shot<Frame, String>({ image, result ->
                assertSame(frame, image)
                saved.add(result)
            }, { fail() })
            if (imageFirst) shot.image(42, frame)
            shot.result(42, "metadata")
            if (!imageFirst) shot.image(42, frame)
            shot.image(43, late)
            shot.cancel()
            assertEquals(listOf("metadata"), saved)
            assertEquals(0, frame.closes)
            assertEquals(1, late.closes)
        }
    }

    @Test fun rejectsMismatchesAndClosesOrphans() {
        var failed = false
        val frame = Frame()
        val shot = Shot<Frame, Int>({ _, _ -> fail() }, { failed = true })
        shot.image(10, frame)
        shot.result(11, 100)
        shot.cancel()
        assertTrue(failed)
        assertEquals(1, frame.closes)
    }

    @Test fun cancellationDisposesPendingAndLateFrames() {
        val shot = Shot<Frame, Int>({ _, _ -> fail() }, { fail() })
        val frames = List(3) { Frame() }
        shot.image(1, frames[0])
        shot.image(1, frames[1])
        shot.cancel()
        shot.image(1, frames[2])
        shot.result(1, 123)
        assertTrue(frames.all { it.closes == 1 })
    }

    @Test fun rotationUsesPhysicalOrientationWithHysteresis() {
        assertEquals(90, stableQuadrant(-1, 90))
        assertEquals(0, stableQuadrant(50, 0))
        assertEquals(90, stableQuadrant(56, 0))
        assertEquals(0, stableQuadrant(359, 270))
        assertEquals(listOf(90,180,270,0), listOf(0,90,180,270).map { captureRotation(90,it) })
    }
}
