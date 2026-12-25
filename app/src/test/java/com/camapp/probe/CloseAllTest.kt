package com.camapp.probe

import org.junit.Assert.*
import org.junit.Test

class CloseAllTest {
    private val names = listOf("shot", "session", "camera", "reader", "preview")
    private val ran = mutableListOf<String>()
    private val reported = mutableListOf<Exception>()

    /** Closes everything in [names], where each one in [broken] throws what is given for it. */
    private fun close(broken: Map<String, Throwable>) {
        val steps = names.map { name ->
            val step: () -> Unit = {
                ran += name
                broken[name]?.let { throw it }
            }
            step
        }
        closeAll(*steps.toTypedArray()) { reported += it }
    }

    @Test fun everyStepRunsInOrderWhicheverOnesFail() {
        for (broken in listOf(emptyList(), listOf("session"), listOf("camera"), listOf("session", "camera"), names)) {
            ran.clear()
            reported.clear()
            close(broken.associateWith { IllegalStateException(it) })
            assertEquals(names, ran)
            assertEquals(broken, reported.map { it.message })
        }
    }

    @Test fun anErrorIsThrownOnlyAfterEveryStepHasRun() {
        val first = OutOfMemoryError("shot")
        val later = AssertionError("camera")
        val exception = IllegalStateException("session")
        val thrown = assertThrows(OutOfMemoryError::class.java) {
            // The last one is the first again, which can't be attached to itself.
            close(mapOf("shot" to first, "session" to exception, "camera" to later, "preview" to first))
        }
        assertSame(first, thrown)
        assertEquals(listOf<Throwable>(later), thrown.suppressedExceptions)
        assertEquals(names, ran)
        assertEquals(listOf<Exception>(exception), reported)
    }
}
