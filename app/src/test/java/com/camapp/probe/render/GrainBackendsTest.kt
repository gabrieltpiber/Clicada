package com.camapp.probe.render

import com.camapp.probe.render.GrainBackend.Gles
import com.camapp.probe.render.GrainBackend.Processor
import com.camapp.probe.render.GrainBackend.Vulkan
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GrainBackendsTest {
    @get:Rule val folder = TemporaryFolder()

    private val file by lazy { folder.root.resolve("backends.txt") }
    private val marker get() = File("${file.path}.running")
    private val paces = mutableMapOf(Processor to 1000L, Vulkan to 100L, Gles to 95L)
    private val tried = mutableListOf<GrainBackend>()

    /** Counts how often anyone waited for storage. */
    private var syncs = 0

    /** What happens as soon as something was written for good. */
    private var onSync = {}

    private var process = 0

    /** The processes that someone else ended, and that didn't crash. */
    private val ended = mutableSetOf<Int>()

    /** As after a restart of the app. */
    private fun backends(phone: String = "S23 1", probe: (GrainBackend) -> Long = paces::getValue) =
        GrainBackends { backend, _, checkActive ->
            checkActive()
            tried += backend
            probe(backend)
        }.apply { keepIn(BackendStore(file, ++process, { it !in ended }, { syncs++; onSync() }) { phone }) }

    /** What a photo develops on. */
    private fun GrainBackends.fastest() = develop(threads = 3, checkActive = {}) { it }

    /**
     * Has the files stay as they were when [work] called what it gets, as if the app had gone down there. A GPU was
     * [marked] as being at work then, or not any more.
     */
    private fun crashDuring(marked: Boolean = true, work: (crash: () -> Unit) -> Unit) {
        val files = listOf(file, marker)
        var left = emptyMap<File, ByteArray>()
        work { left = files.filter { it.exists() }.associateWith { it.readBytes() } }
        assertEquals("Was a GPU marked?", marked, marker in left)
        for (each in files) each.delete()
        for ((each, bytes) in left) each.writeBytes(bytes)
    }

    private fun crashInAPhoto(on: GrainBackend) = crashDuring { crash ->
        backends().develop(3, {}) {
            assertEquals(on, it)
            crash()
        }
    }

    @Test fun choosesTheFastestThatWorks() {
        for ((vulkan, gles, fastest) in listOf(
            Triple(100L, 95L, Vulkan), // Too close to matter.
            Triple(100L, 50L, Gles),
            Triple(0L, 500L, Gles),
            Triple(100L, 0L, Vulkan),
            Triple(2000L, 3000L, Processor),
            Triple(0L, 0L, Processor),
            // Vulkan has a head start on OpenGL, but none on the processor.
            Triple(1050L, 0L, Processor),
            Triple(1050L, 1100L, Processor),
            Triple(1050L, 990L, Gles),
            Triple(1000L, 0L, Vulkan),
        )) {
            file.delete()
            paces += mapOf(Vulkan to vulkan, Gles to gles)
            assertEquals("Vulkan $vulkan, OpenGL $gles", fastest, backends().fastest())
        }
    }

    @Test fun triesEachOnlyOnceUntilThePhoneChanges() {
        repeat(2) { assertEquals(Vulkan, backends().run { fastest(); fastest() }) }
        assertEquals(listOf(Processor, Vulkan, Gles), tried)
        backends(phone = "S23 2").fastest()
        assertEquals(6, tried.size)
    }

    @Test fun triesABusyOneAgainLater() {
        paces[Vulkan] = -1
        val backends = backends()
        assertEquals(Gles, backends.fastest())
        paces[Vulkan] = 100
        assertEquals(Vulkan, backends.fastest())
        assertEquals(listOf(Processor, Vulkan, Gles, Vulkan), tried)
    }

    @Test fun aTrialThatIsStoppedCostsNothing() {
        for (last in 1..3) repeat(3) {
            file.delete()
            val reason = CancellationException()
            var checks = 0
            val thrown = assertThrows(CancellationException::class.java) {
                backends().develop(3, { if (++checks == last) throw reason }) { it }
            }
            assertSame(reason, thrown)
            assertFalse(marker.exists())
        }
        assertEquals(Vulkan, backends().fastest())
    }

    @Test fun aPhotoThatIsStoppedOrFailsCostsNothing() {
        val backends = backends()
        for (reason in listOf(CancellationException(), OutOfMemoryError())) repeat(3) {
            val thrown = assertThrows(Throwable::class.java) { backends.develop(3, {}) { throw reason } }
            assertSame(reason, thrown)
            assertFalse(marker.exists())
        }
        assertEquals(Vulkan, backends.fastest())
        assertEquals(Vulkan, backends().fastest())
    }

    @Test fun leavesABackendAloneThatCrashedInItsTrialTwice() {
        repeat(2) {
            crashDuring { crash ->
                backends {
                    if (it == Vulkan) crash()
                    paces.getValue(it)
                }.fastest()
            }
        }
        tried.clear()
        repeat(2) { assertEquals(Gles, backends().fastest()) }
        assertEquals(listOf(Gles), tried)
    }

    @Test fun leavesABackendAloneThatCrashedInAPhotoTwice() {
        for (backend in listOf(Vulkan, Gles)) repeat(2) { crashInAPhoto(on = backend) }
        repeat(2) { assertEquals(Processor, backends().fastest()) }
        // Whatever it is that crashes may be gone with an update.
        assertEquals(Vulkan, backends(phone = "S23 2").fastest())
    }

    @Test fun aCrashAndAFailureAddUp() {
        crashInAPhoto(on = Vulkan)
        val backends = backends()
        assertEquals(Vulkan, backends.fastest())
        backends.gaveUp(Vulkan)
        assertEquals(Gles, backends().fastest())
    }

    /** The app can go down as soon as a failure is on record, while the photo still has the GPU. */
    @Test fun aFailureCountsOnlyOnce() {
        crashDuring(marked = false) { crash ->
            val backends = backends()
            backends.develop(3, {}) {
                onSync = crash
                backends.gaveUp(it)
                onSync = {}
            }
        }
        assertTrue(file.readText(), "Vulkan.strikes=1" in file.readText())
        assertEquals(Vulkan, backends().fastest())
    }

    /** By the user, or by Android when memory runs out. */
    @Test fun anAppThatSomeoneEndedCostsNothing() {
        repeat(5) {
            crashInAPhoto(on = Vulkan)
            ended += process
        }
        assertEquals(Vulkan, backends().fastest())
        assertFalse(marker.exists())
    }

    /** It worked for the last version, so what it left behind says nothing about this one. */
    @Test fun aCrashBeforeAnUpdateCostsNothing() {
        crashInAPhoto(on = Vulkan)
        crashInAPhoto(on = Vulkan)
        assertEquals(Vulkan, backends(phone = "S23 2").fastest())
        assertFalse("strikes" in file.readText())
    }

    @Test fun leavesABackendAloneThatFailedInAPhoto() {
        val backends = backends()
        backends.fastest()
        repeat(2) { backends.gaveUp(Vulkan) }
        assertEquals(Gles, backends.fastest())
        // It may have been bad luck, but not twice.
        val again = backends()
        assertEquals(Vulkan, again.fastest())
        again.gaveUp(Vulkan)
        assertEquals(Gles, backends().fastest())
    }

    /** The second photo is done first, and the first one crashes after that. */
    @Test fun leavesTheMarkOfAnotherPhotoAlone() {
        repeat(2) {
            crashDuring { crash ->
                val backends = backends()
                backends.develop(3, {}) {
                    assertEquals(Vulkan, it)
                    assertEquals(Processor, elsewhere { backends.fastest() })
                    crash()
                }
            }
        }
        assertEquals(Gles, backends().fastest())
    }

    /** Another photo needn't wait until the first one has tried them all. */
    @Test fun makesDoWithTheProcessorDuringATrial() {
        var meanwhile: GrainBackend? = null
        lateinit var backends: GrainBackends
        backends = backends {
            if (it == Gles) {
                meanwhile = elsewhere { backends.fastest() }
                assertTrue("The trial lost its mark", marker.exists())
            }
            paces.getValue(it)
        }
        assertEquals(Vulkan, backends.fastest())
        assertEquals(Processor, meanwhile)
    }

    /** The microscope develops one small region after another. */
    @Test fun waitsForStorageOnlyWhenItLearnsSomething() {
        val backends = backends()
        backends.fastest()
        assertTrue(syncs > 0)
        syncs = 0
        repeat(50) { backends.fastest() }
        assertEquals(0, syncs)
    }

    /** The strikes would be gone if anything was ever missing from the file. */
    @Test fun staysWholeWhenAWriteFails() {
        crashInAPhoto(on = Vulkan)
        backends().fastest()
        val before = file.readText()
        assertTrue(before, "Vulkan.strikes=1" in before)
        val full = BackendStore(file, ++process, { true }, { throw IOException("Full") }) { "S23 1" }
        assertFalse(full.write(BackendRecord()))
        assertTrue(file.readText(), file.readText() in listOf(before, "S23 1"))

        // As far as the app got before it went down.
        file.writeText(before)
        File("${file.path}.part").writeText("S2")
        crashInAPhoto(on = Vulkan)
        assertEquals(Gles, backends().fastest())
    }

    /** Or a GPU could bring the app down again and again, and nobody would know. */
    @Test fun usesNoGpuThatItCannotKeepTrackOf() {
        val backends = backends()
        assertEquals(Vulkan, backends.fastest())
        assertTrue(marker.mkdir()) // Nothing can be written there now.
        assertEquals(Processor, backends.fastest())
        assertTrue(marker.delete())
        assertEquals(Vulkan, backends.fastest())
    }

    @Test fun startsOverWithFilesThatMakeNoSense() {
        for (text in listOf("", "S23 1\nVulkan.pace=fast\nVulkan.strikes=", "\u0000", "S23 1\nMetal\n1", "S23 1\nVulkan")) {
            for (each in listOf(file, marker)) each.writeText(text)
            assertEquals(text, Vulkan, backends().fastest())
        }
    }

    /** As in a test that only renders. */
    @Test fun worksWithoutAFile() {
        val backends = GrainBackends { backend, _, _ -> paces.getValue(backend) }
        assertEquals(listOf(Vulkan, Vulkan), List(2) { backends.fastest() })
    }

    /** What [work] returns on another thread. */
    private fun <T> elsewhere(work: () -> T): T {
        var result: Result<T>? = null
        Thread { result = runCatching(work) }.apply { start(); join() }
        return result!!.getOrThrow()
    }
}
