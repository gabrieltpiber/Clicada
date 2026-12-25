package com.camapp.probe.raw

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.nio.ByteOrder

class BayerDngTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun normalizesEachSiteBetweenItsBlackLevelAndWhite() {
        val first = intArrayOf(100, 200, 350, 450, 600, 700, 1400, 50)
        val second = intArrayOf(300, 400, 550, 650, 800, 900, 1300, 1400)
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            val dng = TestDng(order)
            dng.mosaic[50713] = dng.shorts(2, 2) // BlackLevelRepeatDim
            dng.mosaic[50714] = dng.rationals(100 to 1, 400 to 2, 300 to 1, 400 to 1) // BlackLevel
            dng.mosaic[50717] = dng.longs(1400) // WhiteLevel

            val rows = read(dng.encode { x, y -> if (y == 2) first[x] else if (y == 3) second[x] else 0 })

            // The range is white less the largest black. Results stay within 0..1.
            assertRow(rows[2], 0f, 0f, 0.25f, 0.25f, 0.5f, 0.5f, 1f, 0f)
            assertRow(rows[3], 0f, 0f, 0.25f, 0.25f, 0.5f, 0.5f, 1f, 1f)
            assertRow(rows[4], 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
        }
    }

    @Test fun readsTheShotMetadata() {
        val dng = TestDng()
        dng.shot[50730] = dng.signedRationals(-3 to 2) // BaselineExposure

        open(dng.encode()).use { raw ->
            assertEquals(6, raw.orientation)
            assertArrayEquals(floatArrayOf(0.5f, 1f, 0.625f), raw.neutral, 0f)
            assertEquals(-1.5f, raw.baselineExposure)
            // As stored, but with each row scaled to add up to its part of D50.
            assertRow(
                raw.forwardMatrix,
                0.436139f, 0.385289f, 0.142772f,
                0.221896f, 0.717498f, 0.060606f,
                -0.014153f, 0.100080f, 0.738973f,
            )
        }
    }

    @Test fun measuresCropPatternAndBlackFromTheActiveArea() {
        val dng = TestDng()
        dng.mosaic[50829] = dng.longs(1, 2, 6, 7) // ActiveArea: top, left, bottom, right
        dng.mosaic[50719] = dng.rationals(1 to 1, 2 to 1) // DefaultCropOrigin: across, down
        dng.mosaic[50720] = dng.longs(4, 3) // DefaultCropSize
        dng.mosaic[50713] = dng.shorts(2, 1) // BlackLevelRepeatDim: one level per row
        dng.mosaic[50714] = dng.shorts(100, 200) // BlackLevel
        val file = dng.encode { _, _ -> 600 }

        open(file).use { raw ->
            assertEquals(listOf(5, 5), listOf(raw.width, raw.height))
            assertEquals(listOf(1, 2, 4, 3), listOf(raw.left, raw.top, raw.cropWidth, raw.cropHeight))
            // The area starts on an odd row, yet its own first row holds red.
            assertEquals(listOf(0, 1, 1, 2), raw.pattern.toList())
        }
        val rows = read(file)
        assertRow(rows[0], *FloatArray(5) { 0.625f })
        assertRow(rows[1], *FloatArray(5) { 0.5f })
    }

    /** Masked pixels are given the brightest value, so a single one that leaked would show. */
    @Test fun exposesNothingButTheActiveArea() {
        val dng = TestDng()
        dng.mosaic[50829] = dng.shorts(1, 3, 4, 7) // ActiveArea: odd on both axes and across strips
        val file = dng.encode { x, y -> if (y in 1..3 && x in 3..6) 100 * (y - 1) + 10 * (x - 3) else 65535 }

        open(file).use { raw ->
            assertEquals(listOf(4, 3), listOf(raw.width, raw.height))
            assertEquals(listOf(0, 0, 4, 3), listOf(raw.left, raw.top, raw.cropWidth, raw.cropHeight))
            for (row in listOf(-1, 3)) {
                assertThrows(IllegalArgumentException::class.java) { raw.readRow(row, FloatArray(4)) }
            }
        }
        val rows = read(file)
        assertRow(rows[0], 0f, 0.01f, 0.02f, 0.03f)
        assertRow(rows[1], 0.1f, 0.11f, 0.12f, 0.13f)
        assertRow(rows[2], 0.2f, 0.21f, 0.22f, 0.23f)
    }

    @Test fun fallsBackToTheDefaultsOfTheSpecification() {
        val dng = TestDng()
        dng.shot.remove(274)
        dng.mosaic.keys.removeAll(setOf(254, 278, 50717))
        dng.mosaic[273] = dng.longs(TestDng.PIXELS_AT)
        dng.mosaic[279] = dng.longs(96)

        open(dng.encode { _, _ -> 13107 }).use { raw ->
            assertEquals(1, raw.orientation)
            assertEquals(0f, raw.baselineExposure)
            assertEquals(listOf(0, 0, 8, 6), listOf(raw.left, raw.top, raw.cropWidth, raw.cropHeight))
            // Without WhiteLevel, white is the largest 16-bit sample.
            assertRow(FloatArray(8).also { raw.readRow(5, it) }, *FloatArray(8) { 0.2f })
        }
    }

    @Test fun findsTheMosaicBehindAnEmbeddedPreview() {
        val file = TestDng().encode(preview = true) { x, y -> 100 * x + y }

        open(file).use { raw ->
            assertEquals(6, raw.orientation)
            assertEquals(8, raw.width)
        }
        assertRow(read(file)[4], 0.004f, 0.104f, 0.204f, 0.304f, 0.404f, 0.504f, 0.604f, 0.704f)
    }

    @Test fun appliesEachSitesGainMapOnce() {
        val dng = TestDng()
        dng.mosaic[51009] = opcodeList( // OpcodeList2, laid out like Camera2's lens shading
            gainMap(0, 0, 6, 8, pitch = 2, rows = 1, columns = 1, 1f),
            gainMap(0, 1, 6, 8, pitch = 2, rows = 1, columns = 1, 1.5f),
            gainMap(1, 0, 6, 8, pitch = 2, rows = 1, columns = 1, 2f),
            gainMap(1, 1, 6, 8, pitch = 2, rows = 1, columns = 1, 3f),
        )

        val rows = read(dng.encode { x, _ -> if (x < 6) 200 else 400 })

        assertRow(rows[4], 0.2f, 0.3f, 0.2f, 0.3f, 0.2f, 0.3f, 0.4f, 0.6f)
        // Gain can't push a sample past white.
        assertRow(rows[5], 0.4f, 0.6f, 0.4f, 0.6f, 0.4f, 0.6f, 0.8f, 1f)
    }

    @Test fun interpolatesGainAtSiteCentresAcrossTheActiveArea() {
        val dng = TestDng()
        dng.mosaic[50829] = dng.longs(1, 3, 5, 7) // ActiveArea: top, left, bottom, right
        dng.mosaic[51009] = opcodeList(
            gainMap(0, 0, 4, 4, pitch = 1, rows = 2, columns = 3, 1f, 2f, 3f, 2f, 3f, 4f),
        )

        val rows = read(dng.encode { _, _ -> 200 })

        // Gain is 1 + 2 (x + 0.5) / 4 + (y + 0.5) / 4, counting from the active area's corner.
        assertRow(rows[0], 0.275f, 0.375f, 0.475f, 0.575f)
        assertRow(rows[3], 0.425f, 0.525f, 0.625f, 0.725f)
    }

    /** Camera2 writes one map per colour. An area with odd edges must not swap their sites. */
    @Test fun keepsVaryingGainOnItsOwnSitesInAnOddActiveArea() {
        val dng = TestDng()
        dng.mosaic[50829] = dng.longs(1, 3, 5, 7)
        dng.mosaic[51009] = opcodeList(
            gainMap(0, 0, 4, 4, pitch = 2, rows = 2, columns = 3, 1f, 2f, 3f, 2f, 3f, 4f),
            gainMap(1, 1, 4, 4, pitch = 2, rows = 1, columns = 2, 2f, 4f),
        )

        val rows = read(dng.encode { _, _ -> 200 })

        assertRow(rows[0], 0.275f, 0.2f, 0.475f, 0.2f)
        assertRow(rows[1], 0.2f, 0.55f, 0.2f, 0.75f)
        assertRow(rows[2], 0.375f, 0.2f, 0.575f, 0.2f)
        assertRow(rows[3], 0.2f, 0.55f, 0.2f, 0.75f)
    }

    @Test fun skipsUnsupportedCorrectionsOnlyWhenTheyAreOptional() {
        val lensWarp = 1
        for (list in listOf(51008, 51009, 51022)) {
            val dng = TestDng()
            dng.mosaic[list] = opcodeList(opcode(lensWarp, optional = true))
            assertRow(read(dng.encode { _, _ -> 200 })[0], *FloatArray(8) { 0.2f })

            dng.mosaic[list] = opcodeList(opcode(lensWarp, optional = false))
            assertRejected("WarpRectilinear", dng.encode())
        }
    }

    @Test fun rejectsMosaicsItCannotReadFaithfully() {
        rejects("Compressed") { mosaic[259] = shorts(7) }
        rejects("16-bit") { mosaic[258] = shorts(12) }
        rejects("16-bit") { mosaic[339] = shorts(3) } // SampleFormat: floating point
        rejects("single plain mosaic") { mosaic[277] = shorts(3) }
        rejects("Bayer mosaic") { mosaic[262] = shorts(34892) } // Already demosaiced
        rejects("Bayer mosaics") { mosaic[33422] = bytes(0, 1, 2, 1) }
        rejects("Bayer mosaics") { mosaic[33421] = shorts(6, 6) }
        rejects("LinearizationTable") { mosaic[50712] = shorts(0, 1000) }
        rejects("BlackLevelDeltaV") { mosaic[50716] = signedRationals(*Array(6) { 1 to 1 }) }
        rejects("beyond 2x2") { mosaic[50713] = shorts(4, 4) }
        rejects("square pixels") { mosaic[50718] = rationals(1 to 1, 2 to 1) }
    }

    @Test fun neverSubstitutesAnEmbeddedPreview() {
        val dng = TestDng()
        dng.mosaic[254] = dng.longs(1) // NewSubfileType: reduced resolution
        assertRejected("Embedded previews", dng.encode(preview = true))
    }

    @Test fun rejectsLevelsAndOrientationsOutOfRange() {
        rejects("WhiteLevel") { mosaic[50714] = shorts(1000) }
        rejects("Orientation") { shot[274] = shorts(9) }
    }

    @Test fun rejectsSizesBeyondItsLimits() {
        rejects("8193x6") { mosaic[256] = longs(8193) }
        rejects("8000x2001") {
            mosaic[256] = longs(8000)
            mosaic[257] = longs(2001)
        }
        rejects("0x6") { mosaic[256] = longs(0) }

        val large = folder.newFile()
        RandomAccessFile(large, "rw").use { it.setLength(BayerDng.MAX_BYTES + 1) }
        val failure = assertThrows(IllegalArgumentException::class.java) { BayerDng.open(large) }
        assertTrue(failure.message, "96 MiB" in failure.message.orEmpty())
    }

    @Test fun rejectsAreasThatDoNotFit() {
        rejects("ActiveArea") { mosaic[50829] = longs(0, 0, 7, 8) }
        rejects("ActiveArea") { mosaic[50829] = longs(4, 0, 4, 8) }
        rejects("ActiveArea") { mosaic[50829] = longs(5, 0, 2, 8) }
        rejects("ActiveArea") { mosaic[50829] = signedLongs(-1, 0, 6, 8) }
        rejects("ActiveArea") { mosaic[50829] = rationals(1 to 2, 0 to 1, 6 to 1, 8 to 1) }
        // Demosaicing needs both rows and both columns of a Bayer cell.
        rejects("smaller than 2x2") { mosaic[50829] = longs(0, 0, 1, 8) }
        rejects("smaller than 2x2") { mosaic[50829] = longs(0, 7, 6, 8) }
        rejects("crop") { mosaic[50720] = longs(9, 6) }
        rejects("crop") { mosaic[50719] = longs(1, 0) }
        rejects("crop") { mosaic[50719] = longs(-1, 0) }
        rejects("crop") { mosaic[50719] = signedLongs(-1, 0) }
        rejects("crop") { // It fits the mosaic, but not the active area.
            mosaic[50829] = longs(1, 1, 5, 7)
            mosaic[50720] = longs(8, 6)
        }
    }

    @Test fun rejectsSizesAndCodesThatAreNotWholeNumbers() {
        rejects("ImageWidth") { mosaic[256] = rationals(17 to 2) }
        rejects("ImageLength") { mosaic[257] = signedLongs(-6) }
        rejects("CFAPattern") { mosaic[33422] = rationals(1 to 2, 3 to 2, 3 to 2, 5 to 2) }
        rejects("BlackLevelRepeatDim") { mosaic[50713] = rationals(3 to 2, 1 to 1) }
    }

    @Test fun rejectsNestedDirectoriesOutsideTheFile() {
        fun rejectsNested(reason: String, offsets: TestDng.() -> Field) = rejects(reason) {
            mosaic[254] = longs(1) // NewSubfileType: a preview, so the reader looks further.
            mosaic[330] = offsets() // SubIFDs
        }

        rejectsNested("SubIFDs") { signedLongs(-2) }
        rejectsNested("SubIFDs") { signedLongs(8, Int.MIN_VALUE) }
        rejectsNested("SubIFDs") { rationals(17 to 2) }
        rejectsNested("incomplete") { longs(-1) } // The largest offset there is.
        rejectsNested("incomplete") { longs(TestDng.PIXELS_AT + 95) }
        rejectsNested("too many images") { longs(*IntArray(33) { 8 }) }
        rejectsNested("too many images") { Field(4, -1, longs(0, 0).value) }
    }

    @Test fun rejectsDamagedStripTables() {
        rejects("StripOffsets") { mosaic[273] = longs(TestDng.PIXELS_AT) }
        rejects("StripOffsets") { mosaic.remove(273) }
        rejects("outside the file") { mosaic[273] = longs(TestDng.PIXELS_AT, TestDng.PIXELS_AT, TestDng.PIXELS_AT + 66) }
        rejects("outside the file") { mosaic[273] = longs(TestDng.PIXELS_AT, -32, TestDng.PIXELS_AT) }
        rejects("too short") { mosaic[279] = longs(32, 31, 32) }
        rejects("RowsPerStrip") { mosaic[278] = longs(0) }
        rejects("RowsPerStrip") { mosaic[278] = signedLongs(-2) }
        rejects("RowsPerStrip") { mosaic[278] = rationals(5 to 2) }
        rejects("StripOffsets") { mosaic[273] = signedLongs(TestDng.PIXELS_AT, -32, TestDng.PIXELS_AT) }
        rejects("StripOffsets") { mosaic[273] = rationals(*Array(3) { 16385 to 2 }) }
        rejects("StripByteCounts") { mosaic[279] = signedLongs(32, -32, 32) }
        rejects("StripByteCounts") { mosaic[279] = rationals(*Array(3) { 65 to 2 }) }
        rejects("outside the file") { mosaic[273] = longs(TestDng.PIXELS_AT, 4, TestDng.PIXELS_AT) } // In the header
    }

    /** Believing any of these would ask for gigabytes. */
    @Test fun checksCountsBeforeReadingValues() {
        rejects("StripOffsets") { mosaic[273] = Field(4, Int.MAX_VALUE, longs(0, 0).value) }
        rejects("AsShotNeutral") { shot[50728] = Field(5, -1, longs(0, 0).value) }
        rejects("implausibly large") { mosaic[51009] = Field(7, Int.MAX_VALUE, longs(0, 0).value) }
    }

    @Test fun rejectsFilesCutShortAnywhere() {
        val whole = TestDng().encode()
        for (size in listOf(0, 1, 6, 8, 9, 100, TestDng.PIXELS_AT, whole.size - 1)) {
            assertRejected("incomplete", whole.copyOf(size))
        }
    }

    @Test fun rejectsFilesThatAreNotDng() {
        assertRejected("isn't a DNG", "This is a letter, not a negative.".toByteArray())
        rejects("isn't a DNG") { shot.remove(50706) } // A TIFF without DNGVersion
    }

    @Test fun rejectsDamagedGainMaps() {
        val map = gainMap(0, 0, 6, 8, pitch = 1, rows = 1, columns = 2, 1f, 2f)
        fun rejectsList(reason: String, list: Field) = rejects(reason) { mosaic[51009] = list }

        rejectsList("OpcodeList2 is damaged", Field(7, 5, byteArrayOf(0, 0, 0, 1, 9)))
        rejectsList("OpcodeList2 is damaged", opcodeList(map).run { Field(7, count - 4, value.copyOf(count - 4)) })
        rejectsList("OpcodeList2 holds", opcodeList(*Array(65) { map }))
        rejectsList("GainMap is damaged", opcodeList(opcode(9, optional = true, data = ByteArray(20))))
        rejectsList("grid", opcodeList(gainMap(0, 0, 6, 8, pitch = 1, rows = 2, columns = 2, 1f, 2f)))
        rejectsList("area", opcodeList(gainMap(0, 0, 6, 8, pitch = 0, rows = 1, columns = 1, 1f)))
        rejectsList("gain", opcodeList(gainMap(0, 0, 6, 8, pitch = 1, rows = 1, columns = 1, Float.NaN)))
        // Applied after demosaicing, where skipping it would leave visible shading.
        rejects("GainMap in OpcodeList3") { mosaic[51022] = opcodeList(map) }
    }

    private fun rejects(reason: String, edit: TestDng.() -> Unit) =
        assertRejected(reason, TestDng().apply(edit).encode())

    private fun assertRejected(reason: String, dng: ByteArray) {
        val failure = assertThrows(reason, IllegalArgumentException::class.java) { open(dng).close() }
        assertTrue("Expected \"$reason\" in: ${failure.message}", reason in failure.message.orEmpty())
    }

    private fun open(dng: ByteArray) = BayerDng.open(folder.newFile().apply { writeBytes(dng) })

    private fun read(dng: ByteArray): List<FloatArray> = open(dng).use { raw ->
        List(raw.height) { y -> FloatArray(raw.width).also { raw.readRow(y, it) } }
    }

    private fun assertRow(actual: FloatArray, vararg expected: Float) = assertArrayEquals(expected, actual, 1e-6f)
}
