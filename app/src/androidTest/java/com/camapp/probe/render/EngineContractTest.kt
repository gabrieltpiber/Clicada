package com.camapp.probe.render

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.os.ParcelFileDescriptor
import com.camapp.probe.render.NeutralRenderer.MAX_BYTES
import com.camapp.probe.render.NeutralRenderer.MAX_PIXELS
import com.camapp.probe.render.NeutralRenderer.MAX_SIDE
import com.camapp.probe.render.NeutralRenderer.MAX_THREADS
import com.camapp.probe.render.NeutralRenderer.MIN_GRAIN_SIDE
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The app has numbers of its own for what the engine knows and takes. If one side changes alone, this fails.
 * What the engine can't be asked for, it gives away by what it refuses: each limit is tried from both sides.
 */
class EngineContractTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun bothKnowTheSameLooksAndTheirBalance() {
        for (look in Look.entries) assertEquals("$look", look.kelvin ?: 0, NeutralRenderer.balance(look.id))
        // Without a gap, or the engine could have a look there that the app doesn't know.
        assertEquals(Look.entries.indices.toList(), Look.entries.map { it.id }.sorted())
        val next = Look.entries.size
        for (id in listOf(next, -1, Int.MIN_VALUE, Int.MAX_VALUE)) {
            val refusal = assertThrows("$id", IllegalStateException::class.java) { NeutralRenderer.balance(id) }
            assertEquals("The engine doesn't know this look.", refusal.message)
        }
    }

    @Test fun bothKnowTheSameBackends() {
        assertEquals(listOf("Processor", "Vulkan", "Gles"), GrainBackend.entries.map { it.name })
        assertTrue("The processor always works", NeutralRenderer.cloudsOn(GrainBackend.Processor.ordinal))
        for (id in listOf(GrainBackend.entries.size, -1, Int.MIN_VALUE, Int.MAX_VALUE)) {
            val refusal = assertThrows("$id", IllegalStateException::class.java) { NeutralRenderer.cloudsOn(id) }
            assertEquals("The engine doesn't know this backend.", refusal.message)
        }
        // Each one that can be used says that it was itself, and only Vulkan can also develop crystals.
        for (backend in GrainBackend.entries) {
            val usable = NeutralRenderer.cloudsOn(backend.ordinal)
            assertEquals("Clouds", backend.takeIf { usable }, developedOn(GrainTexture.Clouds, backend)?.first)
            val crystals = when (backend) {
                GrainBackend.Processor -> true
                GrainBackend.Vulkan -> NeutralRenderer.grainsOnGpu()
                GrainBackend.Gles -> false
            }
            assertEquals("Crystals", backend.takeIf { crystals }, developedOn(GrainTexture.Crystals, backend)?.first)
        }
    }

    /** The processor develops crystals in bands of 64 rows and clouds in bands of 128, which gives them away. */
    @Test fun bothKnowTheSameTextures() {
        assertEquals(listOf("Crystals", "Clouds"), GrainTexture.entries.map { it.name })
        assertEquals(4, developedOn(GrainTexture.Crystals, GrainBackend.Processor)?.second)
        assertEquals(2, developedOn(GrainTexture.Clouds, GrainBackend.Processor)?.second)
    }

    /** What 200 rows with this grain developed on and in how many bands, or null if the [backend] was refused. */
    private fun developedOn(texture: GrainTexture, backend: GrainBackend): Pair<GrainBackend, Int>? {
        var used: GrainBackend? = null
        var bands = 0
        try {
            NeutralRenderer.renderRegion(
                strip, Look.Super16, grain = true, region = Region(1000, 0, 4, 200), backend = backend, texture = texture,
                onProgress = { _, total -> bands = total }, onDeveloped = { used = it },
            )
        } catch (_: IllegalStateException) {
            return null
        }
        return checkNotNull(used) to bands
    }

    private val strip by lazy { write(ChartDng.encode(orientation = 1, across = 51, down = 5)) }

    /** Each aspect leaves its own size of the 240 x 144 chart, so two that trade places can't pass for one another. */
    @Test fun bothKnowTheSameAspects() {
        val file = write(ChartDng.encode(orientation = 1, across = 3, down = 3))
        val sizes = listOf(
            Aspect.Full to (240 to 144),
            Aspect.ThreeTwo to (216 to 144),
            Aspect.FourFive to (180 to 144),
            Aspect.Square to (144 to 144),
            Aspect.Wide to (240 to 135),
        )
        assertEquals(Aspect.entries.toList(), sizes.map { it.first })
        for (look in listOf(Look.Neutral, Look.Daylight)) for (body in 1..FilmBody.entries.size) {
            sizes.forEachIndexed { place, (aspect, size) ->
                assertEquals("$look, $aspect on $body", size, measure(file, look, body, aspect = place + 1))
            }
            for (aspect in listOf(0, -1, Aspect.entries.size + 1, Int.MIN_VALUE, Int.MAX_VALUE)) {
                val refusal = assertThrows("$look, $aspect on $body", IllegalStateException::class.java) {
                    measure(file, look, body, aspect = aspect)
                }
                assertEquals("The engine doesn't know this camera kit.", refusal.message)
            }
        }
    }

    /** Without a body there is no kit, whatever the other numbers are. */
    @Test fun noBodyMeansNoKit() {
        val file = write(ChartDng.encode(orientation = 1, across = 3, down = 3))
        for (look in listOf(Look.Neutral, Look.Daylight)) {
            assertEquals(240 to 144, measure(file, look, body = 0, optic = 0, focalMm = 0, aspect = 0))
            assertEquals(240 to 144, measure(file, look, body = 0, optic = -1, focalMm = 1, aspect = -1))
        }
    }

    /** What the engine measures. It is asked past Kotlin's own [CameraKit], which can't have a number that is wrong. */
    private fun measure(file: File, look: Look, body: Int, optic: Int = 1, focalMm: Int = 35, aspect: Int): Pair<Int, Int> {
        val int = Int::class.javaPrimitiveType
        val float = Float::class.javaPrimitiveType
        val native = NeutralRenderer::class.java.getDeclaredMethod(
            "measure", int, int, float, int, float, float, int, int, int, int, Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val size = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { dng ->
            with(Adjustments()) {
                try {
                    native.invoke(
                        NeutralRenderer, dng.fd, look.id, stops, kelvin, glow, lift, body, optic, focalMm, aspect, false,
                    ) as Long
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            }
        }
        return (size ushr 32).toInt() to size.toInt()
    }

    @Test fun bothTakeAsManyThreads() {
        assertEquals(NeutralRenderer.maxThreads(), MAX_THREADS)
    }

    @Test fun bothTakeFilesOfTheSameSize() {
        val file = write(ChartDng.encode(orientation = 1))
        // Nothing is written behind the chart, so this takes hardly any storage.
        file.resize(MAX_BYTES)
        assertEquals(ChartDng.CROP_WIDTH, NeutralRenderer.check(file))
        file.resize(MAX_BYTES + 1)
        assertEquals("The DNG is larger than ${MAX_BYTES shr 20} MiB.", refusal { NeutralRenderer.check(file) })
    }

    @Test fun bothTakeMosaicsOfTheSameSize() {
        val square = 4000
        assertEquals(MAX_PIXELS, square * square)
        for ((width, height) in listOf(MAX_SIDE to 2, 2 to MAX_SIDE, square to square)) {
            assertFalse("${width}x$height", isTooLarge(width, height))
        }
        // No two sides that are short enough make a smaller mosaic with too many pixels than the last one.
        for ((width, height) in listOf(MAX_SIDE + 1 to 2, 2 to MAX_SIDE + 1, 3727 to 4293)) {
            assertTrue("${width}x$height", isTooLarge(width, height))
        }
    }

    @Test fun bothTakePhotosOfTheSameLengthForGrain() {
        fun develop(length: Int) {
            val dng = ChartDng.encode(orientation = 1, across = 13) { put(Tag.DEFAULT_CROP_SIZE, longs(length, 4)) }
            NeutralRenderer.renderRegion(write(dng), Look.Tungsten, grain = true, region = Region(0, 0, 1, 1))
        }
        develop(MIN_GRAIN_SIDE)
        val short = MIN_GRAIN_SIDE - 1
        assertEquals(
            "The photo is ${short}x4. Film grain needs $MIN_GRAIN_SIDE pixels on the long side.",
            refusal { develop(short) },
        )
    }

    /** The columns differ in colour more than in brightness. Sharing colour would leave little of that. */
    @Test fun aJpegKeepsTheColourOfEveryPixel() {
        val colours = listOf(Color.rgb(190, 60, 90), Color.rgb(40, 120, 140))
        for ((width, height) in listOf(1 to 1, 7 to 9, 64 to 32, 271 to 130)) {
            val pixels = IntArray(width * height) { colours[it % width % 2] }
            val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
            val jpeg = NeutralRenderer.encodeJpeg(bitmap, 100, threads = 1)
            for (threads in listOf(2, MAX_THREADS)) {
                assertTrue(jpeg.contentEquals(NeutralRenderer.encodeJpeg(bitmap, 100, threads)))
            }
            val source = ImageDecoder.createSource(ByteBuffer.wrap(jpeg))
            val readings = listOf(
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size),
                ImageDecoder.decodeBitmap(source) { decoder, _, _ -> decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE },
            )
            for (decoded in readings) {
                assertEquals(width to height, decoded.width to decoded.height)
                assertEquals(ColorSpace.get(ColorSpace.Named.SRGB), decoded.colorSpace)
                val difference = largestDifference(bitmap, decoded)
                assertTrue("$width x $height: $difference", difference <= 4)
            }
            if (width == 1) continue
            val shared = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it) }.toByteArray()
            val android = largestDifference(bitmap, BitmapFactory.decodeByteArray(shared, 0, shared.size))
            assertTrue("Android does so too, by $android", android > 30)
        }
    }

    @Test fun bothTakeTheSameBitmapsForAJpeg() {
        val bitmap = Bitmap.createBitmap(9, 7, Bitmap.Config.ARGB_8888)
        for (quality in listOf(1, 100)) NeutralRenderer.encodeJpeg(bitmap, quality, threads = 1)
        for (quality in listOf(Int.MIN_VALUE, -1, 0, 101)) {
            val reason = refusal { NeutralRenderer.encodeJpeg(bitmap, quality, threads = 1) }
            assertTrue(reason, "from 1 to 100" in reason)
        }
        for (threads in listOf(-1, 0, MAX_THREADS + 1)) {
            assertThrows(IllegalStateException::class.java) { NeutralRenderer.encodeJpeg(bitmap, 95, threads) }
        }
        val others = listOf(
            Bitmap.createBitmap(9, 7, Bitmap.Config.RGB_565),
            Bitmap.createBitmap(9, 7, Bitmap.Config.RGBA_F16),
            checkNotNull(bitmap.copy(Bitmap.Config.HARDWARE, false)),
        )
        for (other in others) {
            assertThrows("${other.config}", IllegalStateException::class.java) {
                NeutralRenderer.encodeJpeg(other, 95, threads = 1)
            }
        }
    }

    /** Over all pixels and channels. */
    private fun largestDifference(one: Bitmap, other: Bitmap): Int {
        val (a, b) = listOf(one, other).map { bitmap ->
            IntArray(bitmap.width * bitmap.height).also {
                bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }
        }
        return a.indices.maxOf { at ->
            listOf<(Int) -> Int>(Color::red, Color::green, Color::blue).maxOf { abs(it(a[at]) - it(b[at])) }
        }
    }

    /** The chart only claims to have this size, so the engine refuses it either way. What counts is why. */
    private fun isTooLarge(width: Int, height: Int): Boolean {
        val file = write(ChartDng.encode(orientation = 1) {
            put(Tag.IMAGE_WIDTH, longs(width))
            put(Tag.IMAGE_LENGTH, longs(height))
        })
        return refusal { NeutralRenderer.check(file) }.startsWith("The mosaic is ${width}x$height.")
    }

    private fun refusal(attempt: () -> Unit): String =
        checkNotNull(assertThrows(IllegalArgumentException::class.java) { attempt() }.message)

    private fun write(dng: ByteArray): File = folder.newFile().apply { writeBytes(dng) }

    private fun File.resize(bytes: Long) = RandomAccessFile(this, "rw").use { it.setLength(bytes) }
}
