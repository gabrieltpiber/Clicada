package com.camapp.probe.raw

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.round

private const val MAX_SIDE = 8192
private const val MAX_PIXELS = 16_000_000
private const val MAX_SUB_IFDS = 32

private const val COLOR_FILTER_ARRAY = 32803
private const val RED = 0
private const val GREEN = 1
private const val BLUE = 2

private val BAYER_PATTERNS = listOf(
    listOf(RED, GREEN, GREEN, BLUE), listOf(BLUE, GREEN, GREEN, RED),
    listOf(GREEN, RED, BLUE, GREEN), listOf(GREEN, BLUE, RED, GREEN),
)

/** The part of the stored mosaic that saw light. Masked pixels can surround it. */
internal class ActiveArea(val top: Int, val left: Int, val height: Int, val width: Int)

/**
 * The Bayer mosaic of an uncompressed 16-bit DNG, such as Camera2's DngCreator writes.
 *
 * Only the active area is exposed, and everything counts from its top left corner. Masked pixels
 * stay out of reach, so interpolating near an edge can't pick them up.
 *
 * Opening checks everything rows and colour depend on and fails with an IllegalArgumentException when
 * the file is damaged or needs a correction that isn't implemented. An embedded preview never stands
 * in for the mosaic. Use an instance from one thread at a time.
 */
internal class BayerDng private constructor(private val file: RandomAccessFile) : Closeable {
    /** Size of the active area. */
    val width: Int
    val height: Int

    /** The default crop. */
    val left: Int
    val top: Int
    val cropWidth: Int
    val cropHeight: Int

    /** How to turn the stored rows upright, as an EXIF orientation from 1 to 8. */
    val orientation: Int

    /** Colours of the top left 2x2 sites, row by row: red 0, green 1, blue 2. */
    val pattern: IntArray

    /** AsShotNeutral: the camera's red, green and blue response to a neutral. Divide by it to balance. */
    val neutral: FloatArray

    /**
     * From white-balanced camera colour to XYZ relative to D50, row by row. A camera calibrated for
     * two lights has them blended for the light of this shot.
     */
    val forwardMatrix: FloatArray

    /** Exposure compensation the camera asks for, in stops. */
    val baselineExposure: Float

    private val strips: Strips
    private val black: FloatArray
    private val scale: Float
    private val gainMaps: List<GainMap>
    private val row: ShortArray

    init {
        require(file.length() <= MAX_BYTES) { "The DNG is larger than ${MAX_BYTES shr 20} MiB." }
        val tiff = Tiff(file)
        val shot = tiff.first
        require(Tag.DNGVersion in shot) { "This isn't a DNG file." }
        val mosaic = tiff.mosaic()
        mosaic.requirePlainSamples()

        val storedWidth = mosaic.whole(Tag.ImageWidth)
        val storedHeight = mosaic.whole(Tag.ImageLength)
        require(storedWidth in 2..MAX_SIDE && storedHeight in 2..MAX_SIDE && storedWidth * storedHeight <= MAX_PIXELS) {
            "The mosaic is ${storedWidth}x$storedHeight. " +
                "At most $MAX_SIDE pixels a side and 16 megapixels are supported."
        }
        val area = mosaic.activeArea(storedWidth, storedHeight)
        width = area.width
        height = area.height
        strips = Strips(file, tiff, mosaic, storedWidth, storedHeight, area)
        row = ShortArray(width)

        pattern = mosaic.bayerPattern()
        black = mosaic.blackLevels()
        val white = mosaic.whole(Tag.WhiteLevel, 0xffff)
        require(white > black.max()) { "${Tag.WhiteLevel} isn't above ${Tag.BlackLevel}." }
        scale = 1 / (white - black.max())
        gainMaps = mosaic.gainMaps(width, height)

        val origin = mosaic.cropPair(Tag.DefaultCropOrigin) ?: listOf(0.0, 0.0)
        val size = mosaic.cropPair(Tag.DefaultCropSize) ?: listOf(width.toDouble(), height.toDouble())
        require(
            origin.all { it >= 0 } && size.all { it >= 1 } &&
                origin[0] + size[0] <= width && origin[1] + size[1] <= height,
        ) { "The default crop lies outside the active area." }
        left = origin[0].toInt()
        top = origin[1].toInt()
        cropWidth = size[0].toInt()
        cropHeight = size[1].toInt()

        orientation = shot.whole(Tag.Orientation, 1)
        require(orientation in 1..8) { "${Tag.Orientation} is out of range." }
        neutral = shot.asShotNeutral()
        forwardMatrix = shot.forwardMatrix(neutral)
        baselineExposure = shot.baselineExposure()
    }

    /**
     * Fills [dest] with row [y] as linear light, from black at 0 to white at 1 and clipped to that
     * range. Gain maps are already applied, white balance isn't.
     */
    fun readRow(y: Int, dest: FloatArray) {
        require(y in 0 until height && dest.size >= width) {
            "Can't read row $y of ${width}x$height into ${dest.size} samples."
        }
        strips.read(y, row)
        val evenBlack = black[(y and 1) * 2]
        val oddBlack = black[(y and 1) * 2 + 1]
        for (x in 0 until width) {
            val sample = row[x].toInt() and 0xffff
            dest[x] = ((sample - if (x and 1 == 0) evenBlack else oddBlack) * scale).coerceIn(0f, 1f)
        }
        for (map in gainMaps) map.apply(y, dest)
    }

    override fun close() = file.close()

    companion object {
        /** The largest file that is opened, and so the largest worth copying into the app. */
        const val MAX_BYTES = 96L shl 20

        fun open(file: File): BayerDng {
            val input = RandomAccessFile(file, "r")
            try {
                return BayerDng(input)
            } catch (failure: Throwable) {
                input.close()
                throw failure
            }
        }
    }
}

/** Camera2 keeps the mosaic in the first directory. Other writers put a preview there instead. */
private fun Tiff.mosaic(): Tiff.Directory {
    val count = first.count(Tag.SubIFDs)
    require(count <= MAX_SUB_IFDS) { "The DNG holds too many images." }
    val nested = first.wholes(Tag.SubIFDs, count.toInt()) ?: LongArray(0)
    val images = sequenceOf(first) + nested.asSequence().map { directory(it) }
    return requireNotNull(images.firstOrNull {
        it.whole(Tag.NewSubfileType, 0) == 0 && it.whole(Tag.PhotometricInterpretation, 0) == COLOR_FILTER_ARRAY
    }) { "The DNG has no Bayer mosaic. Embedded previews aren't used in its place." }
}

private fun Tiff.Directory.requirePlainSamples() {
    require(whole(Tag.Compression, 1) == 1) { "Compressed DNGs aren't supported." }
    require(whole(Tag.BitsPerSample, 1) == 16 && whole(Tag.SampleFormat, 1) == 1) {
        "Only DNGs with 16-bit integer samples are supported."
    }
    require(whole(Tag.SamplesPerPixel, 1) == 1 && whole(Tag.RowInterleaveFactor, 1) == 1 &&
        whole(Tag.ColumnInterleaveFactor, 1) == 1) {
        "Only DNGs with a single plain mosaic are supported."
    }
    for (tag in listOf(Tag.LinearizationTable, Tag.BlackLevelDeltaH, Tag.BlackLevelDeltaV)) {
        require(tag !in this) { "The DNG needs $tag, which isn't supported." }
    }
    val scale = numbers(Tag.DefaultScale, 2)
    require(scale == null || scale[0] == scale[1]) { "DNGs without square pixels aren't supported." }
}

private fun Tiff.Directory.activeArea(width: Int, height: Int): ActiveArea {
    val (top, left, bottom, right) = wholes(Tag.ActiveArea, 4) ?: return ActiveArea(0, 0, height, width)
    require(bottom <= height && right <= width) { "${Tag.ActiveArea} lies outside the mosaic." }
    require(bottom - top >= 2 && right - left >= 2) { "${Tag.ActiveArea} is smaller than 2x2 pixels." }
    return ActiveArea(top.toInt(), left.toInt(), (bottom - top).toInt(), (right - left).toInt())
}

/** The pattern is stated from the active area's corner, like the black levels. */
private fun Tiff.Directory.bayerPattern(): IntArray {
    val square = wholes(Tag.CFARepeatPatternDim, 2)?.all { it == 2L } ?: false
    val colors = if (square) wholes(Tag.CFAPattern, 4)?.map { it.toInt() } else null
    require(
        colors in BAYER_PATTERNS && whole(Tag.CFALayout, 1) == 1 &&
            (wholes(Tag.CFAPlaneColor, 3)?.contentEquals(longArrayOf(0, 1, 2)) ?: true),
    ) { "Only 2x2 red, green and blue Bayer mosaics are supported." }
    return colors!!.toIntArray()
}

/** The black level of each site in a 2x2 cell, row by row. */
private fun Tiff.Directory.blackLevels(): FloatArray {
    val repeat = wholes(Tag.BlackLevelRepeatDim, 2) ?: longArrayOf(1, 1)
    require(repeat.all { it in 1..2 }) { "Black levels that repeat beyond 2x2 aren't supported." }
    val (rows, columns) = repeat.map { it.toInt() }
    val levels = numbers(Tag.BlackLevel, rows * columns) ?: DoubleArray(rows * columns)
    return FloatArray(4) { site -> levels[site / 2 % rows * columns + site % 2 % columns].toFloat() }
}

/** An across and down pair. The specification allows fractions here, which go to the nearest pixel. */
private fun Tiff.Directory.cropPair(tag: Tag) = numbers(tag, 2)?.map { round(it) }
