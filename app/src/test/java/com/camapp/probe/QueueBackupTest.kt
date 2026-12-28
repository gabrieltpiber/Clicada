package com.camapp.probe

import com.camapp.probe.queue.FrameSnapshot
import com.camapp.probe.queue.FrameSnapshot.State
import com.camapp.probe.queue.QueueBackup
import com.camapp.probe.queue.QueueSnapshot
import com.camapp.probe.queue.ScanSnapshot
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class QueueBackupTest {
    @get:Rule val folder = TemporaryFolder()

    private val file by lazy { File(folder.root, "queue/backup.txt") }
    private var syncDirectory: (File) -> Unit = {}
    private val backup get() = QueueBackup(file) { syncDirectory(it) }

    private val snapshot = QueueSnapshot(
        last = 9,
        paused = true,
        frames = listOf(
            FrameSnapshot(7, "CAM_7_1.dng", 1_000, 2_000, "look=Silver\nstops=-0.5", State.Ready, ScanSnapshot("id", "a\nb")),
            FrameSnapshot(2, "IMP_2_1.dng", 3_000, 4_000, "tab\there, \\n and \\\\\r\n", State.Unfinished, null),
            FrameSnapshot(3, "CAM_é_1.dng", 0, 0, "", State.Deleting, null),
        ),
    )

    @Test fun readsWhatItWrote() {
        assertNull(backup.read())
        for (each in listOf(snapshot, QueueSnapshot(last = 4), snapshot.copy(paused = false))) {
            backup.write(each)
            assertEquals(each, backup.read())
        }
        assertEquals(listOf(file.name), file.parentFile!!.list()!!.toList())
    }

    /** The header keeps the old name of the app, or no backup from before the rename could be read. */
    @Test fun keepsTheHeaderFromBeforeTheRename() {
        backup.write(snapshot)
        assertEquals("CamApp queue 1", file.readLines().first())
    }

    @Test fun writesOnlyWhatHasChanged() {
        var writes = 0
        syncDirectory = { writes++ }
        val backup = backup
        backup.write(QueueSnapshot())
        assertFalse("There is nothing to keep yet", file.exists())
        repeat(2) { backup.write(snapshot) }
        assertEquals(1, writes)
        backup.write(QueueSnapshot())
        assertEquals(2, writes)

        val next = this.backup
        next.read()
        next.write(QueueSnapshot())
        assertEquals(2, writes)
    }

    @Test fun aDamagedFileCountsAsNone() {
        backup.write(snapshot)
        val whole = file.readBytes()
        for (index in whole.indices) {
            file.writeBytes(whole.copyOf().apply { this[index] = (this[index].toInt() xor 1).toByte() })
            assertNull("Byte $index", backup.read())
            file.writeBytes(whole.copyOf(index))
            assertNull("Cut off at $index", backup.read())
        }
    }

    @Test fun aFailureIsNotTakenForSuccess() {
        val backup = backup
        backup.write(snapshot)
        syncDirectory = { throw IOException("No space left") }
        val next = snapshot.copy(last = 10)
        assertThrows(IOException::class.java) { backup.write(next) }
        var writes = 0
        syncDirectory = { writes++ }
        backup.write(next)
        assertEquals(1, writes)
        assertEquals(next, backup.read())
    }
}
