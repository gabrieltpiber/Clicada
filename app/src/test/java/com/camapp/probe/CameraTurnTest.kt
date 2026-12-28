package com.camapp.probe

import org.junit.Assert.*
import org.junit.Test

class CameraTurnTest {
    private val turn = CameraTurn()
    private val log = mutableListOf<String>()

    /** What the sessions that are still busy were given to call once they are closed. */
    private val done = mutableListOf<() -> Unit>()

    private fun begin(name: String) = turn.begin { log += "open $name" }
    private fun end(name: String, busy: Boolean) =
        turn.end({ if (busy) done.add(it) else it() }, { log += "release $name" })

    @Test fun aSessionWithoutAPhotoMakesWayAtOnce() {
        begin("a")
        end("a", busy = false)
        begin("b")
        assertEquals(listOf("open a", "release a", "open b"), log)
    }

    @Test fun theNextSessionWaitsForAPhotoThatIsUnderWay() {
        begin("a")
        end("a", busy = true)
        begin("b")
        assertEquals(listOf("open a"), log)
        done.single()()
        assertEquals(listOf("open a", "release a", "open b"), log)
    }

    /** As when the phone is turned twice in a row. */
    @Test fun aSessionThatWasClosedBeforeItsTurnDoesNotLetTheNextOneIn() {
        begin("a")
        end("a", busy = true)
        begin("b")
        end("b", busy = false)
        begin("c")
        assertEquals(listOf("open a", "release b"), log)
        done.single()()
        assertEquals(listOf("open a", "release b", "release a", "open c"), log)
    }

    @Test fun theNextSessionOpensEvenIfTheLastOneCannotBeReleased() {
        turn.end({ done += it }, { throw IllegalStateException("Released already") })
        begin("b")
        assertThrows(IllegalStateException::class.java) { done.single()() }
        assertEquals(listOf("open b"), log)
    }

    /** As when the phone is turned right after the camera was opened. */
    @Test fun theNextSessionWaitsForACameraThatIsStillOpening() {
        val opening = openThenLeave()
        begin("b")
        assertEquals(listOf("open a"), log)

        assertFalse(opening.settle { log += "close camera a" })
        assertEquals(listOf("open a", "close camera a", "release a", "open b"), log)
        // It is over, so another answer changes nothing.
        assertTrue(opening.settle { log += "closed it twice" })
        assertEquals(4, log.size)
    }

    @Test fun aCameraThatFailsToOpenOrTakesTooLongLetsTheNextSessionIn() {
        val opening = openThenLeave()
        begin("b")
        assertFalse(opening.settle())
        assertEquals(listOf("open a", "release a", "open b"), log)
    }

    @Test fun theNextSessionOpensEvenIfTheLateCameraCannotBeClosed() {
        val opening = openThenLeave()
        begin("b")
        assertThrows(IllegalStateException::class.java) { opening.settle { throw IllegalStateException("Gone already") } }
        assertEquals(listOf("open a", "release a", "open b"), log)
    }

    @Test fun aCameraThatArrivesInTimeIsKeptUntilItsSessionLeaves() {
        val opening = CameraOpening()
        opening.begin()
        assertTrue(opening.settle { fail("Closed a camera that is wanted") })
        turn.end(opening::abandon) { log += "release a" }
        assertEquals(listOf("release a"), log)
    }

    /** It never got its turn, so there is nothing to wait for. */
    @Test fun aSessionThatNeverAskedForTheCameraLeavesAtOnce() {
        turn.end(CameraOpening()::abandon) { log += "release a" }
        assertEquals(listOf("release a"), log)
    }

    private fun openThenLeave(): CameraOpening {
        val opening = CameraOpening()
        turn.begin {
            log += "open a"
            opening.begin()
        }
        turn.end(opening::abandon) { log += "release a" }
        return opening
    }
}
