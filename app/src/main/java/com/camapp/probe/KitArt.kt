package com.camapp.probe

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import com.camapp.probe.render.Aspect
import com.camapp.probe.render.FilmBody
import com.camapp.probe.render.Look
import com.camapp.probe.render.Optic
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.random.Random

/** Line art in SVG path data, on a sheet of [width] by [height]. */
internal class LineArt(val width: Float, val height: Float, data: String) {
    val path by lazy { PathParser().parsePathString(data).toPath() }
}

internal val trayArt = LineArt(34f, 24f, "M3 13h28l-3 9H6zM10 13V3h14v10M13 9l3-3 2 2 1-1 2 2")
internal val gridArt = LineArt(22f, 22f, "M2 2h18v18H2zM8 2v18M14 2v18M2 8h18M2 14h18")
private val lensArt = LineArt(
    32f, 32f,
    "M2.5 16a13.5 13.5 0 1 0 27 0a13.5 13.5 0 1 0-27 0M7.5 16a8.5 8.5 0 1 0 17 0a8.5 8.5 0 1 0-17 0" +
        "M11.5 15a5 5 0 0 1 4-3.7",
)
private val finderCorners = LineArt(32f, 32f, "M2 8V2h6M24 2h6v6M30 24v6h-6M8 30H2v-6")

@Composable
internal fun LineIcon(art: LineArt, color: Color, modifier: Modifier = Modifier) =
    Canvas(modifier) { drawLines(art, color) }

private fun DrawScope.drawLines(art: LineArt, color: Color) {
    val zoom = size.width / art.width
    scale(zoom, Offset.Zero) { drawPath(art.path, color, style = Stroke(1.6.dp.toPx() / zoom)) }
}

/**
 * The picture area on the film in millimetres, as cameras for it had it. That is only to compare the films, and not what a
 * photo is cut to. [landscape] is as in [Aspect.ratio].
 */
internal fun FilmBody.millimetres(landscape: Boolean): Size = when (this) {
    FilmBody.Super16 -> Size(12.5f, 7.4f)
    FilmBody.HalfFrame -> Size(18f, 24f)
    FilmBody.FullFrame -> if (landscape) Size(36f, 24f) else Size(24f, 36f)
    FilmBody.MediumFormat -> Size(56f, 56f)
}

/**
 * The shape that pictures are cut to between the corner marks of a finder. Here and below, [landscape] and
 * [sensorAspect] are as in [Aspect.ratio].
 */
@Composable
internal fun BodyIcon(
    aspect: Aspect,
    landscape: Boolean,
    sensorAspect: Float,
    color: Color,
    modifier: Modifier = Modifier,
) = Canvas(modifier) {
    drawLines(finderCorners, color)
    drawFrame(aspect.ratio(landscape, sensorAspect), color, size.minDimension * .69f)
}

/** The outline of a picture alone, on as little room as it is given. */
@Composable
internal fun AspectIcon(
    aspect: Aspect,
    landscape: Boolean,
    sensorAspect: Float,
    color: Color,
    modifier: Modifier = Modifier,
) = Canvas(modifier) { drawFrame(aspect.ratio(landscape, sensorAspect), color, size.minDimension - 1.6.dp.toPx()) }

/** The outline of a picture with this [ratio] of width to height, inside a square with this [side] in the middle. */
private fun DrawScope.drawFrame(ratio: Float, color: Color, side: Float) {
    val picture = fit(ratio, Size(side, side))
    drawRect(color, center - picture.center, picture, style = Stroke(1.6.dp.toPx()))
}

@Composable
internal fun LensIcon(color: Color, modifier: Modifier = Modifier) = LineIcon(lensArt, color, modifier)

/** The four sizes of film over one another, with that of [body] filled in. */
@Composable
internal fun FilmSizes(body: FilmBody, landscape: Boolean, modifier: Modifier = Modifier) = Canvas(modifier) {
    val zoom = size.minDimension / 58
    for (other in FilmBody.entries.sortedByDescending { it.millimetres(landscape).maxDimension }) {
        val film = other.millimetres(landscape) * zoom
        val corner = center - film.center
        if (other == body) drawRect(TactilePalette.orange, corner, film, alpha = .5f)
        val line = if (other == body) TactilePalette.orangeGlow else Color(0xFF77736C)
        drawRect(line, corner, film, style = Stroke((if (other == body) 1.5 else 1.0).dp.toPx()))
    }
}

/** Fine noise that repeats. Half of it darkens and half of it lightens what is under it. */
private val noise by lazy {
    val random = Random(7)
    val pixels = IntArray(NOISE_SIDE * NOISE_SIDE) {
        val value = random.nextInt(-255, 256)
        if (value < 0) Color.Black.copy(alpha = -value / 255f).toArgb() else Color.White.copy(alpha = value / 255f).toArgb()
    }
    Bitmap.createBitmap(pixels, NOISE_SIDE, NOISE_SIDE, Bitmap.Config.ARGB_8888).asImageBitmap()
}
private const val NOISE_SIDE = 128

/** [noise] with grains of so many pixels. */
internal fun noiseBrush(grain: Float): Brush = ShaderBrush(
    ImageShader(noise, TileMode.Repeated, TileMode.Repeated).apply {
        setLocalMatrix(Matrix().apply { setScale(grain, grain) })
    },
)

/** Side of a grain in dp and how strongly it shows. Only a drawing of what the engine does with each format. */
private val FilmBody.grain: Pair<Float, Float>
    get() = when (this) {
        FilmBody.Super16 -> 1.5f to .3f
        FilmBody.HalfFrame -> 1f to .22f
        FilmBody.FullFrame -> .7f to .13f
        FilmBody.MediumFormat -> .5f to .04f
    }

/** A piece of film with the grain and the perforation of its format, and with a picture on it that is cut to [aspect]. */
@Composable
internal fun FilmStripArt(
    body: FilmBody,
    aspect: Aspect,
    landscape: Boolean,
    sensorAspect: Float,
    modifier: Modifier = Modifier,
) = Canvas(modifier) {
    drawRect(Color(0xFF2A1C14))
    val hole = Size(7.dp.toPx(), 6.dp.toPx())
    val edge = 4.dp.toPx()
    val rows = when (body) {
        FilmBody.Super16 -> listOf(size.height - edge - hole.height)
        FilmBody.HalfFrame, FilmBody.FullFrame -> listOf(edge, size.height - edge - hole.height)
        FilmBody.MediumFormat -> emptyList()
    }
    val pitch = (if (body == FilmBody.Super16) 39 else 13).dp.toPx()
    for (top in rows) {
        var left = pitch / 2 - hole.width / 2
        while (left < size.width) {
            drawRoundRect(Color(0xFF090807), Offset(left, top), hole, CornerRadius(1.6.dp.toPx()))
            left += pitch
        }
    }
    val margin = hole.height + 2 * edge
    val top = if (rows.size == 2) margin else edge
    val room = Rect(edge * 2, top, size.width - edge * 2, size.height - if (rows.isEmpty()) edge else margin)
    if (room.width <= 0 || room.height <= 0) return@Canvas
    val picture = fit(aspect.ratio(landscape, sensorAspect), room.size)
    val corner = room.center - picture.center
    inset(corner.x, corner.y, size.width - corner.x - picture.width, size.height - corner.y - picture.height) {
        clipRect { drawScene(Look.Neutral.character) }
        val (side, strength) = body.grain
        drawRect(noiseBrush(side.dp.toPx()), alpha = strength)
    }
}

/** How much of each colour of light gets to the corners, by the numbers of engine/src/film/lens.rs. */
private val vintageFalloff = floatArrayOf(.25f, .36f, .52f)
private val plasticFalloff = floatArrayOf(.55f, .58f, .62f)

/** The share of light left at [distance] from the middle, where a corner is at 1, as a colour to multiply by. */
internal fun falloff(falloff: FloatArray, distance: Float): Color {
    val (red, green, blue) = falloff.map { (1 / (1 + it * distance * distance).pow(2)).pow(1 / 2.2f) }
    return Color(red, green, blue)
}

/**
 * How far each lens has come into view, from 0 to 1. There is more than one only while one gives way to another.
 * A standard lens has nothing to show.
 */
internal data class OpticMix(val soft: Float = 0f, val vintage: Float = 0f, val plastic: Float = 0f) {
    companion object {
        fun of(optic: Optic) = OpticMix(
            soft = if (optic == Optic.SoftFocus) 1f else 0f,
            vintage = if (optic == Optic.VintageCompact) 1f else 0f,
            plastic = if (optic == Optic.PlasticGlass) 1f else 0f,
        )
    }
}

/** What a lens does to the light across a frame, laid over the picture. What it does to sharpness isn't in this. */
internal fun DrawScope.drawOptics(mix: OpticMix) {
    val corner = hypot(size.width, size.height) / 2
    if (corner <= 0) return
    if (mix.soft > 0) {
        val veil = Color(0xFFFFF1DC)
        val glow = Brush.radialGradient(listOf(veil.copy(alpha = .17f), veil.copy(alpha = .08f)), center, corner)
        drawRect(glow, alpha = mix.soft, blendMode = BlendMode.Screen)
    }
    for ((falloff, strength) in listOf(vintageFalloff to mix.vintage, plasticFalloff to mix.plastic)) {
        if (strength <= 0) continue
        val stops = Array(5) { at ->
            val distance = at / 4f
            distance to lerp(Color.White, falloff(falloff, distance), strength)
        }
        drawRect(Brush.radialGradient(*stops, center = center, radius = corner), blendMode = BlendMode.Multiply)
    }
}

/** The finish of a lens barrel, from its light side to its dark one and back, and the ink of its engraving. */
private class Barrel(val light: Color, val dark: Color, val rim: Color, val ink: Color)

private val Optic.barrel: Barrel
    get() = when (this) {
        Optic.Standard -> Barrel(Color(0xFF4A4B4D), Color(0xFF0D0D0E), Color(0xFF2F3032), Color(0xFFF2EFE8))
        Optic.SoftFocus -> Barrel(Color(0xFFFBFAF6), Color(0xFF8D8B86), Color(0xFFDEDBD3), Color(0xFF26231F))
        Optic.VintageCompact -> Barrel(Color(0xFFE9CF97), Color(0xFF6D5225), Color(0xFFC6A563), Color(0xFF2A1D08))
        Optic.PlasticGlass -> Barrel(Color(0xFF3B4A58), Color(0xFF10161C), Color(0xFF26323D), Color(0xFFFFB27F))
    }

private val engraving by lazy { Typeface.create("sans-serif-condensed", Typeface.NORMAL) }

/** A lens seen from the front, with its name engraved around the glass. Drawn on a sheet of 164 by 164. */
@Composable
internal fun LensBarrel(optic: Optic, modifier: Modifier = Modifier) = Canvas(modifier) {
    if (size.isEmpty()) return@Canvas
    val barrel = optic.barrel
    withTransform({ scale(size.width / 164, size.height / 164, Offset.Zero) }) {
        val middle = Offset(82f, 82f)
        val metal = Brush.linearGradient(
            0f to barrel.light, .55f to barrel.dark, 1f to barrel.rim, start = Offset.Zero, end = Offset(164f, 164f),
        )
        drawCircle(Color.Black, 82f, middle + Offset(0f, 2f), alpha = .6f)
        drawCircle(metal, 81f, middle)
        for (ridge in 0 until 72) rotate(ridge * 5f, middle) {
            drawLine(Color.Black, Offset(82f, 3f), Offset(82f, 12f), strokeWidth = 2.6f, alpha = .5f)
        }
        drawCircle(barrel.rim, 69.5f, middle)
        drawCircle(metal, 69f, middle, alpha = .55f)
        drawCircle(Color.Black, 69.5f, middle, alpha = .6f, style = Stroke(1f))
        val arc = Path().apply { arcTo(Rect(middle, 61f), 180f, 180f, forceMoveTo = true) }
        val lettering = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = engraving
            textSize = 10.5f
            letterSpacing = .12f
            textAlign = Paint.Align.CENTER
            color = barrel.ink.toArgb()
        }
        drawContext.canvas.nativeCanvas.drawTextOnPath(optic.label.uppercase(), arc.asAndroidPath(), 0f, 0f, lettering)
        drawCircle(Color(0xFFFF4A26), 4f, Offset(82f, 7.5f))
        drawCircle(Color(0xFF1A0905), 4f, Offset(82f, 7.5f), style = Stroke(1.2f))
        drawCircle(Color(0xFF050505), 55f, middle)
        // The transform leaves the size as it was, so this says where the glass ends on the sheet.
        inset(30f, 30f, size.width - 134, size.height - 134) { drawGlass(optic) }
    }
}

/** The [scene][drawScene] as it looks through the round front of a lens. */
private fun DrawScope.drawGlass(optic: Optic) {
    val round = Path().apply { addOval(Rect(Offset.Zero, size)) }
    clipPath(round) {
        val plain = Look.Neutral.character
        drawScene(plain)
        when (optic) {
            Optic.SoftFocus -> for (zoom in listOf(.94f, .97f, 1.03f, 1.06f)) {
                scale(zoom) { drawScene(plain, alpha = .16f) }
            }
            Optic.PlasticGlass -> {
                // Only around the middle, which stays clear.
                val rim = Path().apply {
                    fillType = PathFillType.EvenOdd
                    addOval(Rect(Offset.Zero, size))
                    addOval(Rect(center, size.minDimension * .24f))
                }
                clipPath(rim) {
                    for (step in 1..6) scale(1 + step * .025f) { drawScene(plain, alpha = .24f) }
                }
            }
            Optic.Standard, Optic.VintageCompact -> {}
        }
        drawOptics(OpticMix.of(optic))
        // Reflections on the coating.
        val shine = Offset(size.width * .3f, size.height * .16f)
        drawRect(Brush.radialGradient(listOf(Color.White.copy(alpha = .5f), Color.Transparent), shine, size.width * .26f))
        val coating = Brush.radialGradient(
            .7f to Color.Transparent, .86f to Color(0x597850C8), 1f to Color(0xBF000000),
            center = center, radius = size.minDimension / 2,
        )
        drawRect(coating)
    }
}
