package com.camapp.probe.render

import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.test.platform.app.InstrumentationRegistry
import com.camapp.probe.Recipe
import com.camapp.probe.finishScan
import com.camapp.probe.queue.ScanFiles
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

/** Makes the scan of a file with a recipe by the means of a plan, and says how that went. Runs count from 1. */
private typealias Measure = (File, Recipe, RenderBenchmarkTest.Plan, run: Int) -> List<Pair<String, Any>>

/**
 * Times whole renders of the private originals on a phone, which it only ever reads. It does nothing
 * unless asked to:
 *
 *     adb shell am instrument -w -r -e class com.camapp.probe.render.RenderBenchmarkTest
 *         -e clicadaBench true [-e benchFile CAM_1.dng] [-e benchLooks Tungsten,Daylight,Super16]
 *         [-e benchGrain true] [-e benchTextures Crystals,Clouds] [-e benchBackends Processor,Vulkan,Gles]
 *         [-e benchBody MediumFormat] [-e benchRuns 1] [-e benchThreads 3]
 *         com.camapp.probe.test/androidx.test.runner.AndroidJUnitRunner
 *
 * A look that is named more than once in benchLooks still runs only once, where it comes up first.
 *
 * Each render makes one line of key=value pairs, both in the output of that command and in the log
 * under ClicadaBench. Equal checksums mean equal pixels, and neither the threads nor the backend may ever change
 * them. The mode is smooth, grain for crystals, or clouds. Without benchTextures, there are only crystals.
 *
 * With benchBody, all of them are taken with that [FilmBody] and the usual lens, and each line also has the body. It
 * decides the frame and the grain, whatever the look.
 *
 * Without benchBackends, grain develops on what the app would choose, which the backend of a line then tells. For the
 * first photo with clouds that takes in the trial of each backend. Every backend that is named has a render of its own,
 * which fails if that can't be used. Crystals only know the processor and Vulkan. A render that
 * fails has an error on its line instead of measurements. The others still go ahead, and the test fails at the end.
 *
 * To time all that it takes until a scan is kept, and not only the render, add the name of that test. It makes at
 * least two runs of each case, which is a file in a look and mode, and says pass=first or pass=repeat:
 *
 *     -e class com.camapp.probe.render.RenderBenchmarkTest#benchmarksEachStageOfAScan
 *
 * That is only the order of the runs, and not whether caches were empty. Those last as long as the process, so a first
 * pass can find what earlier files, looks, modes or tests left there, and a repeat can miss what was dropped since.
 * For a first pass with as little kept as possible, ask for this test alone with one file, one look and benchGrain
 * false. With grain, the smooth case always goes before it.
 */
class RenderBenchmarkTest {
    @get:Rule val folder = TemporaryFolder()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val power = context.getSystemService(PowerManager::class.java)

    @Test fun benchmarksThePrivateOriginals() = benchmarkIfAsked(leastRuns = 1, ::measure)

    @Test fun benchmarksEachStageOfAScan() = benchmarkIfAsked(leastRuns = 2, ::measureStages)

    private fun benchmarkIfAsked(leastRuns: Int, measure: Measure) {
        val arguments = InstrumentationRegistry.getArguments()
        // Not an assumption, as the usual checks shouldn't report a skipped test.
        if (!arguments.flag(SWITCH, default = false)) {
            Log.i(TAG, "Not benchmarking without -e $SWITCH true")
            return
        }
        benchmark(Plan.of(arguments, context.noBackupFilesDir, leastRuns), measure) { line ->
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
                    "size", "backend", "ms", "checksum", "pssMiB", "thermalBefore", "thermalAfter",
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

    @Test fun rendersWithTheBodyThatIsAskedFor() {
        folder.newFile("chart.dng").writeBytes(ChartDng.encode(orientation = 1))
        assertEquals(null, Plan.of(smooth(), folder.root).kit)
        val side = minOf(ChartDng.CROP_WIDTH, ChartDng.CROP_HEIGHT)
        for (measuring in listOf<Measure>(::measure, ::measureStages)) {
            val lines = mutableListOf<String>()
            benchmark(Plan.of(smooth("benchBody" to "MediumFormat"), folder.root), measuring) { lines += it }
            val run = lines.map(::fields).single()
            assertEquals(listOf("device", "api", "file", "look", "body", "mode"), run.keys.take(6))
            assertEquals("MediumFormat", run["body"])
            assertEquals("${side}x$side", run["size"])
        }
        for (body in FilmBody.entries) {
            assertEquals(CameraKit(body), Plan.of(smooth("benchBody" to body.name), folder.root).kit)
        }
    }

    @Test fun smokeStagesFormat() {
        folder.newFile("chart.dng").writeBytes(ChartDng.encode(orientation = 1))
        val lines = mutableListOf<String>()
        benchmark(Plan.of(smooth(), folder.root, leastRuns = 2), ::measureStages) { lines += it }

        val runs = lines.map(::fields)
        assertEquals(listOf("first", "repeat"), runs.map { it["pass"] })
        for (run in runs) {
            assertEquals(
                listOf(
                    "device", "api", "file", "look", "mode", "threads", "run", "pass",
                    "size", "backend", "renderMs", "checksum", "finishMs", "writeMs", "jpegKiB",
                    "javaKiBBefore", "javaKiBAfter", "nativeKiBBefore", "nativeKiBAfter",
                    "thermalBefore", "thermalAfter",
                ),
                run.keys.toList(),
            )
            assertEquals("${ChartDng.CROP_WIDTH}x${ChartDng.CROP_HEIGHT}", run["size"])
            for (stage in listOf("renderMs", "finishMs", "writeMs")) {
                assertTrue("$stage in $run", run.getValue(stage).toDouble() >= 0)
            }
            for (heap in listOf("javaKiBBefore", "javaKiBAfter", "nativeKiBBefore", "nativeKiBAfter")) {
                assertTrue("$heap in $run", run.getValue(heap).toLong() > 0)
            }
        }
        assertEquals(runs[0]["checksum"], runs[1]["checksum"])
        assertEquals(runs[0]["jpegKiB"], runs[1]["jpegKiB"])
    }

    @Test fun tellsTheFirstPassOfEachCaseFromItsRepeats() {
        val chart = sliver()
        for (name in listOf("a.dng", "b.dng")) folder.newFile(name).writeBytes(chart)
        // A look that is asked for twice is still one case.
        val arguments = bundle("benchLooks" to "Neutral,Tungsten,Neutral", "benchGrain" to "true", "benchRuns" to "3")
        val lines = mutableListOf<String>()
        benchmark(Plan.of(arguments, folder.root, leastRuns = 2), ::measureStages) { lines += it }

        // Neutral has no grain, so each file has three cases.
        val expected = listOf("a.dng", "b.dng").flatMap { file ->
            listOf("Neutral smooth", "Tungsten smooth", "Tungsten grain").flatMap { case ->
                listOf("1 first", "2 repeat", "3 repeat").map { "$file $case $it" }
            }
        }
        val passes = lines.map(::fields).map { run ->
            listOf("file", "look", "mode", "run", "pass").joinToString(" ") { run[it].orEmpty() }
        }
        assertEquals(expected, passes)
    }

    /** A GPU that can be used may still be busy with another photo. */
    @Test fun tellsWhatEachRenderDevelopedOn() {
        val file = folder.newFile("chart.dng").apply { writeBytes(sliver()) }
        val plan = Plan.of(bundle("benchLooks" to "Tungsten"), folder.root)
        fun modes(measuring: Measure): List<String> {
            val lines = mutableListOf<String>()
            benchmark(plan, measuring) { lines += it }
            return lines.map(::fields).map { "${it["mode"]} ${it["backend"]}" }
        }
        val expected = if (NeutralRenderer.grainsOnGpu()) GrainBackend.Vulkan else GrainBackend.Processor
        for (measuring in listOf<Measure>(::measure, ::measureStages)) {
            assertEquals(listOf("smooth Processor", "grain $expected"), modes(measuring))

            var meanwhile = emptyList<String>()
            NeutralRenderer.render(
                file, Look.Tungsten, grain = true, onProgress = { _, _ -> meanwhile = modes(measuring) },
            )
            assertEquals(listOf("smooth Processor", "grain Processor"), meanwhile)
        }
    }

    @Test fun rendersEachTextureOnEachBackend() {
        folder.newFile("chart.dng").writeBytes(sliver())
        val arguments = bundle(
            "benchLooks" to "Tungsten", "benchTextures" to "Clouds,Crystals", "benchBackends" to "Processor",
        )
        val lines = mutableListOf<String>()
        benchmark(Plan.of(arguments, folder.root)) { lines += it }
        val modes = lines.map(::fields).map { "${it["mode"]} ${it["backend"]}" }
        assertEquals(listOf("smooth Processor", "clouds Processor", "grain Processor"), modes)

        // Nothing develops crystals with OpenGL, so this mustn't end up somewhere else.
        val forced = Plan.of(bundle("benchLooks" to "Tungsten", "benchBackends" to "Gles"), folder.root)
        lines.clear()
        assertThrows(AssertionError::class.java) { benchmark(forced) { lines += it } }
        assertEquals(listOf(false, true), lines.map(::fields).map { "error" in it })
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
            "benchBody" to "Large", "benchBody" to "",
            "benchTextures" to "Sand", "benchBackends" to "Metal", "benchBackends" to "",
            "benchRuns" to "0", "benchRuns" to "many",
            "benchThreads" to "0", "benchThreads" to "9", "benchThreads" to "many",
        )
        for (mistake in mistakes) assertRefused(mistake.first) { Plan.of(bundle(mistake), folder.root) }
    }

    private fun assertRefused(name: String, parse: () -> Unit) {
        val refusal = assertThrows(name, IllegalArgumentException::class.java) { parse() }
        assertTrue("$refusal", name in refusal.message.orEmpty())
    }

    /** Grain needs a long photo. This is as long as a whole frame, but only four pixels high to be quick. */
    private fun sliver(): ByteArray {
        val across = 51
        return ChartDng.encode(orientation = 1, across = across) {
            put(Tag.DEFAULT_CROP_SIZE, longs(ChartDng.CROP_WIDTH * across, 4))
        }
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
    private fun benchmark(plan: Plan, measuring: Measure = ::measure, report: (String) -> Unit) {
        var renders = 0
        val failures = mutableListOf<Throwable>()
        for (file in plan.files) for (look in plan.looks) for ((texture, backend) in plan.cases) {
            // Neutral has no crystals, so it would be the same smooth render again.
            if (texture != null && !look.film) continue
            val recipe = Recipe.of(look, texture != null, kit = plan.kit, texture = texture ?: GrainTexture.Crystals)
            for (run in 1..plan.runs) {
                val outcome = runCatching { measuring(file, recipe, plan.copy(backend = backend), run) }.getOrElse { failure ->
                    failures += failure
                    listOf("error" to failure)
                }
                val render = listOfNotNull<Pair<String, Any>>(
                    "device" to Build.MODEL,
                    "api" to Build.VERSION.SDK_INT,
                    "file" to file.name,
                    "look" to look.name,
                    plan.kit?.let { "body" to it.body.name },
                    "mode" to when (texture) {
                        null -> "smooth"
                        GrainTexture.Crystals -> "grain"
                        GrainTexture.Clouds -> "clouds"
                    },
                    "threads" to plan.threads,
                    "run" to run,
                )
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

    @Suppress("UNUSED_PARAMETER")
    private fun measure(file: File, recipe: Recipe, plan: Plan, run: Int): List<Pair<String, Any>> {
        val thermalBefore = power.currentThermalStatus
        val (rendered, ms) = timed { render(file, recipe, plan) }
        val (bitmap, backend) = rendered
        try {
            val thermalAfter = power.currentThermalStatus
            // What is left with the bitmap in memory, not the peak while it was rendered.
            val memory = Debug.MemoryInfo().also(Debug::getMemoryInfo)
            return listOf(
                "size" to "${bitmap.width}x${bitmap.height}",
                "backend" to backend,
                "ms" to ms,
                "checksum" to bitmap.checksum(),
                "pssMiB" to memory.totalPss / 1024,
                "thermalBefore" to thermalBefore,
                "thermalAfter" to thermalAfter,
            )
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Measures the render, then the JPEG with the preview, then the files of the scan with their thumbnail. What the
     * heaps have gained in the end is what stays in caches, as the scan itself is gone by then.
     */
    private fun measureStages(file: File, recipe: Recipe, plan: Plan, run: Int): List<Pair<String, Any>> {
        val thermalBefore = power.currentThermalStatus
        val (javaBefore, nativeBefore) = heapsKiB()
        val stages = timeStages(file, recipe, plan)
        val (javaAfter, nativeAfter) = heapsKiB()
        return listOf("pass" to if (run == 1) "first" else "repeat") + stages + listOf(
            "javaKiBBefore" to javaBefore,
            "javaKiBAfter" to javaAfter,
            "nativeKiBBefore" to nativeBefore,
            "nativeKiBAfter" to nativeAfter,
            "thermalBefore" to thermalBefore,
            "thermalAfter" to power.currentThermalStatus,
        )
    }

    private fun timeStages(file: File, recipe: Recipe, plan: Plan): List<Pair<String, Any>> {
        val (rendered, renderMs) = timed { render(file, recipe, plan) }
        val (bitmap, backend) = rendered
        val size = "${bitmap.width}x${bitmap.height}"
        val checksum = bitmap.checksum()
        val (scan, finishMs) = timed { finishScan(bitmap, recipe) }
        scan.preview.asAndroidBitmap().recycle()
        // On the same storage as the scans of the app, so that it takes as long to sync.
        val scans = folder.newFolder()
        val (_, writeMs) = try {
            timed { ScanFiles(scans).write("scan", scan.jpeg) }
        } finally {
            scans.deleteRecursively()
        }
        return listOf(
            "size" to size,
            "backend" to backend,
            "renderMs" to renderMs,
            "checksum" to checksum,
            "finishMs" to finishMs,
            "writeMs" to writeMs,
            "jpegKiB" to scan.jpeg.size / 1024,
        )
    }

    /** The scan, and what its grain developed on. */
    private fun render(file: File, recipe: Recipe, plan: Plan): Pair<Bitmap, GrainBackend> {
        var backend: GrainBackend? = null
        val bitmap = NeutralRenderer.render(
            file, recipe.look, recipe.grain, threads = plan.threads, backend = plan.backend, kit = recipe.kit,
            texture = recipe.texture, onDeveloped = { backend = it },
        )
        return bitmap to checkNotNull(backend)
    }

    /** What is in use of the heap of the app, and of the one of native code, which the engine's caches are on. */
    private fun heapsKiB(): Pair<Long, Long> {
        val java = Runtime.getRuntime()
        java.gc()
        java.runFinalization()
        java.gc()
        return (java.totalMemory() - java.freeMemory()) / 1024 to Debug.getNativeHeapAllocatedSize() / 1024
    }

    /** What [work] returns, and how many milliseconds it took. */
    private fun <T> timed(work: () -> T): Pair<T, String> {
        val started = SystemClock.elapsedRealtimeNanos()
        val result = work()
        val elapsed = SystemClock.elapsedRealtimeNanos() - started
        return result to String.format(Locale.ROOT, "%.1f", elapsed / 1e6)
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

    /** What to render: each file in each look, smooth and perhaps then with each grain, [runs] times each. */
    internal data class Plan(
        val files: List<File>,
        val looks: List<Look>,
        /** No grain, or its texture with what to develop it on. No backend leaves that to the app. */
        val cases: List<Pair<GrainTexture?, GrainBackend?>>,
        val runs: Int,
        val threads: Int,
        /** What all of them are taken with. None leaves the photo as it is. */
        val kit: CameraKit? = null,
        /** The one of the case that is being measured. */
        val backend: GrainBackend? = null,
    ) {
        companion object {
            /** Never plans fewer than [leastRuns] of each. */
            fun of(arguments: Bundle, originals: File, leastRuns: Int = 1) = Plan(
                files = files(originals, arguments.getString("benchFile")),
                looks = arguments.getString("benchLooks", "Tungsten,Daylight,Super16")
                    .split(',').map { look(it.trim()) }.distinct(),
                cases = cases(arguments),
                runs = runs(arguments.getString("benchRuns", "1")).coerceAtLeast(leastRuns),
                threads = threads(arguments.getString("benchThreads", "${NeutralRenderer.DEFAULT_THREADS}")),
                kit = arguments.getString("benchBody")?.let { CameraKit(body(it)) },
            )

            private fun cases(arguments: Bundle): List<Pair<GrainTexture?, GrainBackend?>> {
                val textures = arguments.choices("benchTextures", GrainTexture.entries) ?: listOf(GrainTexture.Crystals)
                val backends = arguments.choices("benchBackends", GrainBackend.entries) ?: listOf(null)
                val grainy = textures.flatMap { texture -> backends.map { texture to it } }
                return listOf(null to null) + if (arguments.flag("benchGrain", default = true)) grainy else emptyList()
            }

            /** Null if nobody chose any. */
            private fun <T : Enum<T>> Bundle.choices(argument: String, entries: List<T>): List<T>? =
                getString(argument)?.split(',')?.map { name ->
                    requireNotNull(entries.find { it.name == name.trim() }) {
                        "$argument has \"$name\", but takes any of ${entries.joinToString(",")}"
                    }
                }?.distinct()

            private fun look(name: String) = requireNotNull(Look.entries.find { it.name == name }) {
                "benchLooks has \"$name\", but takes any of ${Look.entries.joinToString(",")}"
            }

            private fun body(name: String) = requireNotNull(FilmBody.entries.find { it.name == name }) {
                "benchBody is \"$name\", but has to be one of ${FilmBody.entries.joinToString(",")}"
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
