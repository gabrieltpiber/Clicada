package com.camapp.probe.render

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.system.OsConstants
import com.camapp.probe.queue.replaceDurably
import com.camapp.probe.queue.syncDirectory
import java.io.File
import java.io.IOException

/** What is known about the backends of a phone. */
internal data class BackendRecord(
    /** Of all that were tried, as [GrainBackends] gets them. */
    val paces: Map<GrainBackend, Long> = emptyMap(),
    /** How often each brought the app down or failed in a photo. */
    val strikes: Map<GrainBackend, Int> = emptyMap(),
) {
    fun withStrike(backend: GrainBackend) = copy(strikes = strikes + (backend to (strikes[backend] ?: 0) + 1))
}

/**
 * Keeps a [BackendRecord] in a [file], and beside it which backend is at work right now. If that is still there after
 * a restart, the app went down meanwhile. It costs the backend a strike if [crashed] says that this process, whose
 * number it gets, ended by itself and not because someone ended it.
 *
 * Both only count for the same [phone], one line that names everything that can change how a backend does. Neither
 * that nor the files are looked at before they are needed. [process] is the number of the one that is running.
 */
internal class BackendStore(
    private val file: File,
    private val process: Int,
    private val crashed: (process: Int) -> Boolean,
    private val syncDirectory: (File) -> Unit = File::syncDirectory,
    phone: () -> String,
) {
    private val phone by lazy(phone)
    private val marker = File("${file.path}.running")

    /** Call it only once, before anything else, as it takes in what the last process left behind. */
    fun read(): BackendRecord {
        val saved = saved()
        val left = left()
        if (left == null || !crashed(left.second)) {
            marker.delete()
            return saved
        }
        val next = saved.withStrike(left.first)
        // The other way round, a crash in between would cost nothing.
        if (write(next)) marker.delete()
        return next
    }

    /** Returns whether it was kept. If not, what was kept before still is. */
    fun write(record: BackendRecord): Boolean {
        val lines = listOf(phone) + record.paces.map { (backend, pace) -> "${backend.name}.pace=$pace" } +
            record.strikes.map { (backend, strikes) -> "${backend.name}.strikes=$strikes" }
        return succeeds { file.replaceDurably(lines.joinToString("\n").toByteArray(), syncDirectory) }
    }

    /**
     * Notes that [backend] is at work until [unmark]. Returns false if storage fails. A crash of the app can't undo
     * the note, but one of the whole phone can, unless it is [durable]. That would take too long for a small region.
     */
    fun mark(backend: GrainBackend, durable: Boolean): Boolean {
        val note = "$phone\n${backend.name}\n$process".toByteArray()
        return succeeds { if (durable) marker.replaceDurably(note, syncDirectory) else marker.writeBytes(note) }
    }

    fun unmark() {
        marker.delete()
    }

    private fun saved(): BackendRecord {
        val lines = linesOf(file)
        if (lines.firstOrNull() != phone) return BackendRecord()
        val fields = lines.drop(1).associate { it.substringBefore('=') to it.substringAfter('=') }
        fun numbers(name: String) = GrainBackend.entries.mapNotNull { backend ->
            fields["${backend.name}.$name"]?.toLongOrNull()?.let { backend to it }
        }.toMap()
        return BackendRecord(numbers("pace"), numbers("strikes").mapValues { it.value.toInt() })
    }

    /** The backend that the last process was at work with, and the number of that process. */
    private fun left(): Pair<GrainBackend, Int>? {
        val lines = linesOf(marker)
        if (lines.size != 3 || lines[0] != phone) return null
        val backend = GrainBackend.entries.find { it.name == lines[1] } ?: return null
        return lines[2].toIntOrNull()?.let { backend to it }
    }

    private fun linesOf(file: File): List<String> = try {
        file.readLines()
    } catch (_: IOException) {
        emptyList()
    }

    private fun succeeds(write: () -> Unit): Boolean = try {
        write()
        true
    } catch (_: IOException) {
        false
    }

    companion object {
        /** The one of the [app]. */
        fun of(app: Context) = BackendStore(
            File(app.noBackupFilesDir, "grain-backends.txt"),
            Process.myPid(),
            crashed = { crashed(app, it) },
        ) {
            // A new driver or engine has to prove itself again.
            "${Build.FINGERPRINT} ${app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime}"
        }

        /**
         * Whether a [process] of the [app] may have been brought down by native code. The user or Android ending it
         * doesn't count, but an end that nobody knows of does, as the whole phone may have gone down. Before
         * Android 11, nobody ever knows.
         */
        private fun crashed(app: Context, process: Int): Boolean {
            if (Build.VERSION.SDK_INT < 30) return true
            val exit = app.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(app.packageName, process, 1).firstOrNull() ?: return true
            return when (exit.reason) {
                ApplicationExitInfo.REASON_UNKNOWN, ApplicationExitInfo.REASON_CRASH_NATIVE -> true
                // Phones that don't report a lack of memory as such say that they killed the app.
                ApplicationExitInfo.REASON_SIGNALED -> exit.status != OsConstants.SIGKILL
                else -> false
            }
        }
    }
}
