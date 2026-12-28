package com.camapp.probe.render

import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val TAG = "ClicadaBench"
private const val SWITCH = "clicadaBench"
private const val MOST_FILES = 3

/**
 * Times whole renders of the private originals on a phone, which it only ever reads. It does nothing
 * unless asked to:
 *
 *     adb shell am instrument -w -r -e class com.camapp.probe.render.RenderBenchmarkTest
 *         -e clicadaBench true [-e benchFile CAM_1.dng] [-e benchLooks Tungsten,Daylight,Super16]
 *         [-e benchGrain true] [-e benchRuns 1] [-e benchThreads 3]
 *         com.camapp.probe.test/androidx.test.runner.AndroidJUnitRunner
 *
 * Each render makes one line of key=value pairs, both in the output of that command and in the log
 * under ClicadaBench. Equal checksums mean equal pixels, and the number of threads must never change
 * them. A render that fails has an error on its line instead of measurements. The others still go
 * ahead, and the test fails at the end.
 */
class RenderBenchmarkTest {
    @get:Rule val folder = TemporaryFolder()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val power = context.getSystemService(PowerManager::class.java)

    @Test fun benchmarksThePrivateOriginals() {
        val arguments = InstrumentationRegistry.getArguments()
        // Not an assumption, as the usual checks shouldn't report a skipped test.
        if (!arguments.flag(SWITCH, default = false)) {
            Log.i(TAG, "Not benchmarking without -e $SWITCH true")
            return
        }
        benchmark(Plan.of(arguments, context.noBackupFilesDir)) { line ->
            Log.i(TAG, line)
            instrumentation.sendStatus(0, Bundle().apply { putString(SWITCH, line) })
        }
    }

    /** Keeps the benchmark working between the times that anybody runs it. */
    @Test fun smokeBenchmarkFormat() {
        folder.newFile("chart.dng").writeBytes(ChartDng.encode(orientation = 1))
        val lines = mutableListOf<String>()
        benchmark(Plan.of(smooth("benchRuns" to "2", "benchThreads" to "5"), folder.root)) { lines += it }

        val runs = lines.map(::fields)
        assertEquals(listOf("1", "2"), runs.map { it["run"] })
        for (run in runs) {
            assertEquals(
                listOf(
                    "device", "api", "file", "look", "mode", "threads", "run",
                    "size", "ms", "checksum", "pssMiB", "thermalBefore", "thermalAfter",
                ),
                run.keys.toList(),
            )
            assertEquals("chart.dng", run["file"])
            assertEquals("Tungsten", run["look"])
            assertEquals("smooth", run["mode"])
            assertEquals("5", run["threads"])
            assertEquals("${ChartDng.CROP_WIDTH}x${ChartDng.CROP_HEIGHT}", run["size"])
            assertTrue("$run", run.getValue("ms").toDouble() > 0)
            assertTrue("$run", run.getValue("checksum").matches(Regex("[0-9a-f]{16}")))
        }
        assertEquals(runs[0]["checksum"], runs[1]["checksum"])
    }

    @Test fun carriesOnAfterARenderFailsButStillFails() {
        val chart = ChartDng.encode(orientation = 1)
        folder.newFile("chart.dng").writeBytes(chart)
        // The larger file goes first, so the chart is only rendered if the benchmark carries on.
        folder.newFile("broken.dng").writeBytes(ByteArray(chart.size + 1))
        val lines = mutableListOf<String>()
        val failure = assertThrows(AssertionError::class.java) {
            benchmark(Plan.of(smooth(), folder.root)) { lines += it }
        }

        assertTrue("$failure", failure.message.orEmpty().startsWith("1 of 2 renders failed"))
        val (broken, rendered) = lines.map(::fields)
        assertEquals(
            listOf("device", "api", "file", "look", "mode", "threads", "run", "error"),
            broken.keys.toList(),
        )
        assertEquals("broken.dng", broken["file"])
        assertEquals("chart.dng", rendered["file"])
        assertFalse("$rendered", "error" in rendered)
    }

    @Test fun refusesArgumentsItDoesNotUnderstand() {
        assertFalse(Bundle().flag(SWITCH, default = false))
        assertFalse(bundle(SWITCH to "false").flag(SWITCH, default = false))
        assertTrue(bundle(SWITCH to "true").flag(SWITCH, default = false))
        for (value in listOf("True", "1", "yes", "")) {
            assertRefused(SWITCH) { bundle(SWITCH to value).flag(SWITCH, default = false) }
        }

        folder.newFile("chart.dng")
        assertEquals(NeutralRenderer.DEFAULT_THREADS, Plan.of(Bundle(), folder.root).threads)
        val mistakes = listOf(
            "benchFile" to "missing.dng", "benchFile" to "../chart.dng",
            "benchLooks" to "Tungsten,Sepia", "benchLooks" to "",
            "benchGrain" to "yes",
            "benchRuns" to "0", "benchRuns" to "many",
            "benchThreads" to "0", "benchThreads" to "9", "benchThreads" to "many",
        )
        for (mistake in mistakes) assertRefused(mistake.first) { Plan.of(bundle(mistake), folder.root) }
    }

    private fun assertRefused(name: String, parse: () -> Unit) {
        val refusal = assertThrows(name, IllegalArgumentException::class.java) { parse() }
        assertTrue("$refusal", name in refusal.message.orEmpty())
    }

    private fun smooth(vararg more: Pair<String, String>) =
        bundle("benchLooks" to "Tungsten", "benchGrain" to "false", *more)

    private fun bundle(vararg arguments: Pair<String, String>) =
        Bundle().apply { arguments.forEach { (name, value) -> putString(name, value) } }

    private fun fields(line: String) =
        line.split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }

    /**
     * Reports each render as soon as it is done, so a long benchmark that is cut short isn't lost. Fails
     * at the end if any of them did.
     */
    private fun benchmark(plan: Plan, report: (String) -> Unit) {
        var renders = 0
        val failures = mutableListOf<Throwable>()
        for (file in plan.files) for (look in plan.looks) for (grain in plan.grains) {
            // Neutral has no crystals, so it would be the same smooth render again.
            if (grain && !look.film) continue
            for (run in 1..plan.runs) {
                val render = listOf<Pair<String, Any>>(
                    "device" to Build.MODEL,
                    "api" to Build.VERSION.SDK_INT,
                    "file" to file.name,
                    "look" to look.name,
                    "mode" to if (grain) "grain" else "smooth",
                    "threads" to plan.threads,
                    "run" to run,
                )
                val outcome = runCatching { measure(file, look, grain, plan.threads) }.getOrElse { failure ->
                    failures += failure
                    listOf("error" to failure)
                }
                renders++
                report((render + outcome).joinToString(" ") { (key, value) -> "$key=${value.asWord()}" })
            }
        }
        if (failures.isNotEmpty()) {
            val summary = "${failures.size} of $renders renders failed, the first with this cause"
            throw AssertionError(summary, failures.first())
        }
    }

    /** Values can't have spaces, as those separate the pairs. */
    private fun Any.asWord() = toString().replace(Regex("\\s+"), "_")

    private fun measure(file: File, look: Look, grain: Boolean, threads: Int): List<Pair<String, Any>> {
        val thermalBefore = power.currentThermalStatus
        val started = SystemClock.elapsedRealtimeNanos()
        val bitmap = NeutralRenderer.render(file, look, grain, threads = threads)
        val elapsed = SystemClock.elapsedRealtimeNanos() - started
        try {
            val thermalAfter = power.currentThermalStatus
            // What is left with the bitmap in memory, not the peak while it was rendered.
            val memory = Debug.MemoryInfo().also(Debug::getMemoryInfo)
            return listOf(
                "size" to "${bitmap.width}x${bitmap.height}",
                "ms" to String.format(Locale.ROOT, "%.1f", elapsed / 1e6),
                "checksum" to bitmap.checksum(),
                "pssMiB" to memory.totalPss / 1024,
                "thermalBefore" to thermalBefore,
                "thermalAfter" to thermalAfter,
            )
        } finally {
            bitmap.recycle()
        }
    }

    /** FNV-1a over the pixels as little-endian ARGB. */
    private fun Bitmap.checksum(): String {
        val row = IntArray(width)
        var hash = 0xcbf29ce484222325uL
        for (y in 0 until height) {
            getPixels(row, 0, width, 0, y, width, 1)
            for (pixel in row) for (shift in 0..24 step 8) {
                hash = (hash xor (pixel ushr shift and 0xff).toULong()) * 0x100000001b3uL
            }
        }
        return hash.toString(16).padStart(16, '0')
    }

    /** What to render: each file in each look, smooth and perhaps then with grain, [runs] times each. */
    private class Plan(
        val files: List<File>,
        val looks: List<Look>,
        val grains: List<Boolean>,
        val runs: Int,
        val threads: Int,
    ) {
        companion object {
            fun of(arguments: Bundle, originals: File) = Plan(
                files = files(originals, arguments.getString("benchFile")),
                looks = arguments.getString("benchLooks", "Tungsten,Daylight,Super16")
                    .split(',').map { look(it.trim()) },
                grains = if (arguments.flag("benchGrain", default = true)) listOf(false, true) else listOf(false),
                runs = runs(arguments.getString("benchRuns", "1")),
                threads = threads(arguments.getString("benchThreads", "${NeutralRenderer.DEFAULT_THREADS}")),
            )

            private fun look(name: String) = requireNotNull(Look.entries.find { it.name == name }) {
                "benchLooks has \"$name\", but takes any of ${Look.entries.joinToString(",")}"
            }

            private fun runs(text: String) = requireNotNull(text.toIntOrNull()?.takeIf { it > 0 }) {
                "benchRuns is \"$text\", but has to be a whole number from 1"
            }

            private fun threads(text: String): Int {
                val range = 1..NeutralRenderer.MAX_THREADS
                return requireNotNull(text.toIntOrNull()?.takeIf { it in range }) {
                    "benchThreads is \"$text\", but has to be a whole number from ${range.first} to ${range.last}"
                }
            }

            /** The one called [name], or the largest if there is no name. */
            private fun files(originals: File, name: String?): List<File> {
                if (name != null) {
                    require(name == File(name).name) { "benchFile is \"$name\", but has to be a name without a path" }
                    val file = File(originals, name)
                    require(file.isFile) { "benchFile is \"$name\", but there is no such original" }
                    return listOf(file)
                }
                val negatives = originals.listFiles { file -> file.isFile && file.extension == "dng" }.orEmpty()
                require(negatives.isNotEmpty()) { "There are no originals to benchmark" }
                // Sizes are often equal, and the same files have to come up every time.
                return negatives.sortedWith(compareByDescending<File> { it.length() }.thenBy { it.name })
                    .take(MOST_FILES)
            }
        }
    }
}

private fun Bundle.flag(name: String, default: Boolean): Boolean {
    val text = getString(name) ?: return default
    return requireNotNull(text.toBooleanStrictOrNull()) { "$name is \"$text\", but has to be \"true\" or \"false\"" }
}
