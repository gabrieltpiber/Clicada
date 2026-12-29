package com.camapp.probe

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import com.camapp.probe.render.Look

/** One shape on a carton, in SVG path data on a sheet of [CARTON]. It is filled unless it has a [stroke]. */
internal class Mark(val color: Color, val data: String, val stroke: Float = 0f) {
    val path by lazy { PathParser().parsePathString(data).toPath() }
}

/** The printed box of a look. It is a label that is easy to tell from the others, not a preview. */
internal class Carton(val paper: Color, val ink: Color, val marks: List<Mark>)

/** The sheet that the marks are drawn on, and the part of it below the lettering. */
private val CARTON = Rect(0f, 0f, 96f, 100f)
private val CARTON_ART = Rect(0f, 36f, 96f, 98f)

private fun disc(x: Int, y: Int, across: Int, down: Int = across) =
    "M${x - across} ${y}a$across $down 0 1 0 ${2 * across} 0a$across $down 0 1 0 ${-2 * across} 0z"

private fun carton(paper: Long, ink: Long, vararg marks: Mark) = Carton(Color(paper), Color(ink), marks.toList())

private fun mark(color: Long, data: String, stroke: Float = 0f) = Mark(Color(color), data, stroke)

private val cartons: Map<Look, Carton> = Look.entries.associateWith {
    when (it) {
        Look.Tungsten -> carton(0xFFF1DCB2, 0xFF3B120A,
            mark(0xFFE9741C, disc(58, 74, 34) + disc(58, 74, 24), stroke = 5f),
            mark(0xFFA52A17, disc(58, 74, 14)))
        Look.NightCity -> carton(0xFF1A1238, 0xFFFFFFFF,
            mark(0xFFFF2F7E, "M0 78 96 34v24L0 102z"),
            mark(0xFFFFD91F, "M0 102 96 58v8L0 110z"),
            mark(0xFF18CFE0, "M0 110 96 66v40H0z"))
        Look.Daylight -> carton(0xFF1C6FC4, 0xFFFFFFFF,
            mark(0xFFFFC825, disc(50, 66, 22)),
            mark(0xFFFFFFFF, "M0 74h96v7H0z"),
            mark(0xFF0D4683, "M0 81h96v19H0z"))
        Look.Midnight -> carton(0xFF0C1C3D, 0xFFFFFFFF,
            mark(0xFFB9D4FF, disc(54, 66, 25)),
            mark(0xFF0C1C3D, disc(43, 59, 23)),
            mark(0xFF3C7DF0, "M0 92h96v8H0z"))
        Look.Silver -> carton(0xFFD9D8D3, 0xFF111111,
            mark(0xFF161616, "M0 38h96v3H0zM0 47h96v5H0zM0 58h96v8H0zM0 72h96v11H0zM0 88h96v12H0z"))
        Look.Neutral -> carton(0xFFF3F1EA, 0xFF222222,
            mark(0xFFA9A59B, "M12 42h64v46H12zM12 65h64M44 42v46", stroke = 1.5f))
        Look.Ochre -> carton(0xFFD9A13B, 0xFF2B1606,
            mark(0xFFF3DFAE, "M0 66q26-26 52-8t44-6v48H0z"),
            mark(0xFF8A4A1C, "M0 88q34-26 58-10t38-6v28H0z"))
        Look.ThreeStrip -> carton(0xFFF4EFE2, 0xFF222222,
            mark(0xFFD3262B, "M0 38h32v62H0z"),
            mark(0xFF128A4A, "M32 38h32v62H32z"),
            mark(0xFF1F4FB5, "M64 38h32v62H64z"))
        Look.Portrait -> carton(0xFFEFC4AD, 0xFF43160F,
            mark(0xFFFBEADD, disc(46, 68, 24, 30)),
            mark(0xFFC65F4A, disc(46, 68, 15, 20)))
        Look.BleachBypass -> carton(0xFF9BA6A4, 0xFF0E1112,
            mark(0xFF1F2425, "M0 100V58l96-20v62z"),
            mark(0xFFE6EAE8, "m0 82 96-20v9L0 91z"))
        Look.Lagoon -> carton(0xFF0D7F86, 0xFFFFFFFF,
            mark(0xFFBDEEE6, "M-6 52q17-14 34 0t34 0 34 0 34 0M-6 68q17-14 34 0t34 0 34 0 34 0", stroke = 5f),
            mark(0xFFFF8A66, "M0 82h96v18H0z"))
        Look.Instant -> carton(0xFFFAF7EE, 0xFF222222,
            mark(0xFFE2574C, "M0 44h96v11H0z"),
            mark(0xFFF2B63C, "M0 55h96v11H0z"),
            mark(0xFF4AA37A, "M0 66h96v11H0z"),
            mark(0xFF3479B8, "M0 77h96v11H0z"))
        Look.Super16 -> carton(0xFF4F5A2B, 0xFFFFFFFF,
            mark(0xFFD8522B, "M0 40h96v40H0z"),
            mark(0xFFE8CF8A, "M8 85h10v9H8zM28 85h10v9H28zM48 85h10v9H48zM68 85h10v9H68z"))
        Look.Ortho -> carton(0xFFB5182A, 0xFFFFFFFF,
            mark(0xFFF6EFE6, "M46 42a27 27 0 0 0 0 54z"),
            mark(0xFF111111, "M46 42a27 27 0 0 1 0 54z"))
        Look.BlackSun -> carton(0xFF24211F, 0xFFF1E9DC,
            mark(0xFFE07A2C, disc(48, 68, 27), stroke = 3f),
            mark(0xFF050505, disc(48, 68, 22)))
        // A cloud in front of another, and rain.
        Look.Overcast -> carton(0xFF5F7384, 0xFFFFFFFF,
            mark(0xFF93A4B0, "M34 62a13 13 0 0 1 2-26 18 18 0 0 1 34-1 14 14 0 0 1 8 27z"),
            mark(0xFFE6EBED, "M22 77a13 13 0 0 1 1-26 19 19 0 0 1 36-2 14 14 0 0 1 7 28z"),
            mark(0xFFC3CED6, "M26 82l-5 12M41 82l-5 12M56 82l-5 12M71 82l-5 12", stroke = 2.5f))
        // The last rays over a black horizon.
        Look.Afternoon -> carton(0xFF1B110B, 0xFFFFE2B0,
            mark(0xFFF39A1F, "M48 92-10 78V60zM48 92-2 40h20zM48 92 38 36h20zM48 92 78 40h20zM48 92l58-32v18z"),
            mark(0xFFFFD27A, disc(48, 88, 20)),
            mark(0xFF0A0605, "M0 88h96v12H0z"))
        // A screen between curtains, over the heads of the audience.
        Look.Matinee -> carton(0xFFA9C9A4, 0xFF12372A,
            mark(0xFFF6F2DC, "M0 36h96v64H0z"),
            mark(0xFF2C6B50, "M0 36h38q-2 24-25 30 9 10 9 34H0z"),
            mark(0xFF2C6B50, "M96 36H58q2 24 25 30-9 10-9 34h22z"),
            mark(0xFF12372A, "M0 100V90q8-11 16 0 8-11 16 0 8-11 16 0 8-11 16 0 8-11 16 0 8-11 16 0v10z"))
        // Two colours, and what they make together.
        Look.TwoStrip -> carton(0xFFF6E3C5, 0xFF3A1A12,
            mark(0xFFE4572E, disc(34, 67, 25)),
            mark(0xFF17908A, disc(62, 67, 25)),
            mark(0xFF3A1A12, "M48 46.3a25 25 0 0 1 0 41.4 25 25 0 0 1 0-41.4z"))
        // Two baths that cross.
        Look.CrossProcess -> carton(0xFFE6DE2C, 0xFF0C2B30,
            mark(0xFFE3266A, "M96 36v22L30 100H0V97z"),
            mark(0xFF0A8E92, "M0 36v22l66 42h30V97z"),
            mark(0xFF0C2B30, "M48 66.6 65.3 77.6 48 88.6 30.7 77.6z"))
        // A slide in its mount.
        Look.Chrome -> carton(0xFF2B3139, 0xFFFFFFFF,
            mark(0xFFF2F1EC, "M37 40h44a4 4 0 0 1 4 4v49a4 4 0 0 1-4 4H37a4 4 0 0 1-4-4V44a4 4 0 0 1 4-4z"),
            mark(0xFF0B45D6, "M42 51h34v35H42z"),
            mark(0xFFFFD21A, disc(67, 61, 5)),
            mark(0xFFE30F1C, "M42 86V75l11-10 9 9 6-5 8 8v9z"))
        // Embers, brighter towards the heart of the fire.
        Look.Redscale -> carton(0xFF2B0905, 0xFFFFC487,
            mark(0xFF7C180B, disc(48, 102, 62)),
            mark(0xFFC23A10, disc(48, 102, 46)),
            mark(0xFFF07C1C, disc(48, 102, 30)),
            mark(0xFFFFC65C, disc(48, 102, 15)))
        // A front with three arches.
        Look.Pastel -> carton(0xFFBBDCE8, 0xFF27405C,
            mark(0xFFF2A69C, "M8 48h80v52H8z"),
            mark(0xFFFCF2DE, "M4 41h88v8H4z"),
            mark(0xFFFCF2DE, "M15 100V67a9 9 0 0 1 18 0v33zM63 100V67a9 9 0 0 1 18 0v33z"),
            mark(0xFF86CDB8, "M38 100V65a10 10 0 0 1 20 0v35z"))
        // A lamp beside a heavy curtain.
        Look.Velvet -> carton(0xFF0F3A2D, 0xFFF6D79A,
            mark(0xFFF0A238, disc(19, 57, 11)),
            mark(0xFFB5122B, "M42 36h54v64H34q12-30 8-64z"),
            mark(0xFF6B0A1D, "M54 36h7q3 34-4 64h-9q9-32 6-64zM73 36h6q4 34 0 64h-9q6-32 3-64zM90 36h6v64h-6q3-32 0-64z"))
        // A stain and specks on faded paper.
        Look.Expired -> carton(0xFFD9CC96, 0xFF3D2145,
            mark(0xFF8A5779, "M0 74q24-18 48-5t48-11v42H0z"),
            mark(0xFFA9812F, disc(62, 59, 18), stroke = 4f),
            mark(0xFF3D2145, disc(22, 52, 4) + disc(33, 61, 2) + disc(82, 82, 5) + disc(71, 90, 2) + disc(14, 65, 2)))
    }
}

internal val Look.carton: Carton get() = cartons.getValue(this)

/** Fills this with the art of a carton, or with only the part below its lettering. */
internal fun DrawScope.drawCarton(carton: Carton, lettered: Boolean) {
    val sheet = if (lettered) CARTON else CARTON_ART
    drawRect(carton.paper)
    clipRect {
        withTransform({
            scale(size.width / sheet.width, size.height / sheet.height, Offset.Zero)
            translate(-sheet.left, -sheet.top)
        }) {
            for (mark in carton.marks) {
                drawPath(mark.path, mark.color, style = if (mark.stroke > 0) Stroke(mark.stroke) else Fill)
            }
        }
    }
}

/** The sheet that a cartridge is drawn on. */
internal val CARTRIDGE = Size(92f, 138f)

/** The metal of a cartridge's caps and spool, from left to right. */
private val capMetal = Brush.horizontalGradient(
    0f to Color(0xFF111111), .32f to Color(0xFFA3A29E), .52f to Color(0xFF3A3A3C), 1f to Color(0xFF050505),
)

/** The light on a round body, from left to right. */
private val roundness = Brush.horizontalGradient(
    0f to Color(0xB3000000), .2f to Color(0x0F000000), .33f to Color(0x80FFFFFF), .47f to Color(0x00FFFFFF),
    .74f to Color(0x29000000), 1f to Color(0xCC000000),
)

/** A 35 mm cartridge with the art of a [carton] around it. */
internal fun DrawScope.drawCartridge(carton: Carton) {
    val across = size.width / CARTRIDGE.width
    val down = size.height / CARTRIDGE.height
    fun cap(left: Float, top: Float, width: Float, height: Float) = translate(left * across, top * down) {
        drawRoundRect(capMetal, size = Size(width * across, height * down), cornerRadius = CornerRadius(2.dp.toPx()))
    }
    cap(31f, 0f, 30f, 16f)
    cap(36f, 127f, 20f, 9f)
    inset(6 * across, 22 * down, 6 * across, 20 * down) {
        drawCarton(carton, lettered = true)
        drawRect(roundness)
    }
    cap(3f, 12f, 86f, 11f)
    cap(3f, 117f, 86f, 11f)
}

/**
 * Roughly what a look does to colours, for illustrations only. The numbers were picked by eye to go with the
 * looks' summaries. The engine works on light and knows nothing of them, so never pass this off as a preview.
 */
internal class Character(
    private val saturation: Float = 1f,
    private val gain: List<Float> = listOf(1f, 1f, 1f),
    /** How much red, green and blue count towards grey, for black and white. */
    private val greys: List<Float>? = null,
    /** How much red, green and blue there is in each of the three, for colours that run together. */
    private val blend: List<List<Float>>? = null,
    /** What comes of no light, a quarter, half, three quarters and all of it, for each of the colours. */
    private val curves: List<List<Float>> = emptyList(),
    /** The colour that lamps bleed into. */
    val halo: Color? = null,
) {
    init {
        require(blend == null || greys == null) { "A character can't both blend colours and turn them to grey" }
    }

    fun of(color: Color): Color {
        val seen = listOf(color.red, color.green, color.blue)
        val light = blend?.map { it.mix(seen) } ?: seen
        val grey = (greys ?: LUMINANCE).mix(light)
        val (red, green, blue) = light.mapIndexed { at, part ->
            val mixed = if (greys != null) grey else gain[at] * (grey + (part - grey) * saturation)
            curve(curves.getOrNull(at) ?: curves.firstOrNull(), mixed.coerceIn(0f, 1f))
        }
        return Color(red, green, blue, color.alpha)
    }

    /** What these shares of each part add up to. */
    private fun List<Float>.mix(parts: List<Float>) = zip(parts) { share, part -> share * part }.sum()

    private fun curve(points: List<Float>?, value: Float): Float {
        if (points == null) return value
        val place = value * (points.size - 1)
        val from = place.toInt().coerceAtMost(points.size - 2)
        return points[from] + (points[from + 1] - points[from]) * (place - from)
    }

    private companion object {
        val LUMINANCE = listOf(.2126f, .7152f, .0722f)
    }
}

private val characters: Map<Look, Character> = Look.entries.associateWith {
    when (it) {
        Look.Neutral -> Character()
        Look.Tungsten -> Character(1.08f, listOf(1.13f, .98f, .76f), curves = listOf(
            listOf(0f, .22f, .54f, .82f, 1f), listOf(0f, .2f, .49f, .77f, .98f), listOf(.02f, .22f, .47f, .72f, .94f),
        ), halo = Color(0xFFFF290D))
        Look.NightCity -> Character(1.22f, listOf(1.04f, .95f, 1f), curves = listOf(
            listOf(.045f, .2f, .53f, .87f, 1f), listOf(.01f, .145f, .43f, .76f, .97f), listOf(.17f, .37f, .56f, .69f, .8f),
        ), halo = Color(0xFFFF8029))
        Look.Daylight -> Character(1.04f, listOf(1.02f, 1.01f, .98f), curves = listOf(
            listOf(.01f, .3f, .57f, .8f, 1f), listOf(.01f, .3f, .57f, .8f, 1f), listOf(.01f, .29f, .56f, .79f, 1f),
        ))
        Look.Midnight -> Character(.9f, listOf(.72f, .92f, 1.2f), curves = listOf(
            listOf(0f, .17f, .42f, .7f, .95f), listOf(.01f, .2f, .47f, .76f, .98f), listOf(.06f, .29f, .57f, .84f, 1f),
        ), halo = Color(0xFF246BFF))
        Look.Silver -> Character(greys = listOf(.36f, .5f, .14f), curves = listOf(listOf(0f, .24f, .55f, .82f, 1f)))
        Look.Ochre -> Character(.62f, listOf(1.16f, 1.01f, .72f), curves = listOf(
            listOf(.04f, .31f, .6f, .84f, 1f), listOf(.03f, .27f, .54f, .79f, .96f), listOf(.03f, .24f, .46f, .68f, .86f),
        ))
        Look.ThreeStrip -> Character(1.85f, listOf(1.06f, 1f, 1.02f), curves = listOf(
            listOf(0f, .2f, .54f, .85f, 1f), listOf(0f, .2f, .52f, .82f, 1f), listOf(0f, .21f, .53f, .83f, 1f),
        ))
        Look.Portrait -> Character(.86f, listOf(1.09f, 1.01f, .94f), curves = listOf(
            listOf(.05f, .35f, .63f, .83f, .95f), listOf(.045f, .32f, .59f, .8f, .93f), listOf(.05f, .31f, .57f, .77f, .91f),
        ))
        Look.BleachBypass -> Character(.32f, curves = listOf(
            listOf(0f, .11f, .5f, .87f, 1f), listOf(0f, .11f, .5f, .87f, 1f), listOf(0f, .12f, .5f, .86f, 1f),
        ))
        Look.Lagoon -> Character(1f, listOf(1.05f, 1f, .97f), curves = listOf(
            listOf(0f, .15f, .55f, .87f, 1f), listOf(.07f, .29f, .54f, .79f, .97f), listOf(.12f, .35f, .54f, .73f, .9f),
        ))
        Look.Instant -> Character(.7f, listOf(1.05f, 1f, .93f), curves = listOf(
            listOf(.17f, .4f, .65f, .85f, .97f), listOf(.14f, .35f, .59f, .8f, .93f), listOf(.14f, .32f, .51f, .69f, .8f),
        ))
        Look.Super16 -> Character(.86f, listOf(1.07f, 1.03f, .7f), curves = listOf(
            listOf(.025f, .25f, .54f, .8f, .97f), listOf(.035f, .27f, .54f, .78f, .95f), listOf(.03f, .22f, .45f, .68f, .88f),
        ))
        Look.BlackSun -> Character(greys = listOf(.78f, .3f, -.08f), curves = listOf(listOf(0f, .12f, .5f, .88f, 1f)))
        Look.Ortho -> Character(greys = listOf(-.06f, .4f, .72f), curves = listOf(listOf(0f, .21f, .56f, .86f, 1f)))
        Look.Overcast -> Character(.68f, listOf(1.02f, 1f, .98f), curves = listOf(
            listOf(0f, .18f, .5f, .81f, 1f), listOf(0f, .18f, .5f, .8f, .99f), listOf(.01f, .19f, .5f, .8f, .99f),
        ))
        Look.Afternoon -> Character(1.12f, listOf(1.06f, 1f, .92f), curves = listOf(
            listOf(0f, .21f, .57f, .88f, 1f), listOf(0f, .2f, .53f, .81f, .95f), listOf(0f, .2f, .48f, .69f, .8f),
        ))
        Look.Matinee -> Character(.78f, listOf(1f, 1.02f, .97f), curves = listOf(
            listOf(.05f, .28f, .55f, .77f, .92f), listOf(.09f, .33f, .58f, .79f, .94f), listOf(.06f, .29f, .54f, .75f, .9f),
        ))
        Look.TwoStrip -> Character(
            blend = listOf(listOf(1.1f, -.3f, .2f), listOf(-.1f, .95f, .15f), listOf(-.2f, .7f, .5f)),
            curves = listOf(listOf(0f, .2f, .53f, .83f, 1f)),
        )
        Look.CrossProcess -> Character(1.4f, listOf(1.04f, 1.03f, .88f), curves = listOf(
            listOf(.01f, .13f, .53f, .93f, 1f), listOf(.09f, .24f, .54f, .83f, .97f), listOf(.1f, .26f, .41f, .54f, .64f),
        ))
        Look.Chrome -> Character(1.38f, curves = listOf(
            listOf(0f, .09f, .47f, .86f, 1f), listOf(0f, .09f, .46f, .84f, 1f), listOf(0f, .1f, .47f, .84f, 1f),
        ))
        Look.Redscale -> Character(
            blend = listOf(listOf(.6f, .3f, .1f), listOf(.05f, .75f, .2f), listOf(.05f, .55f, .4f)),
            curves = listOf(
                listOf(.05f, .29f, .55f, .77f, .89f), listOf(.05f, .08f, .23f, .47f, .72f), listOf(.05f, .055f, .07f, .19f, .42f),
            ),
        )
        Look.Pastel -> Character(.74f, listOf(1f, 1.02f, 1.02f), curves = listOf(
            listOf(.05f, .39f, .67f, .82f, .9f), listOf(.05f, .4f, .66f, .81f, .89f), listOf(.05f, .4f, .62f, .76f, .84f),
        ))
        Look.Velvet -> Character(1.25f, listOf(1.09f, .98f, .84f), curves = listOf(
            listOf(.015f, .15f, .5f, .83f, .96f), listOf(.08f, .18f, .43f, .71f, .86f), listOf(.04f, .16f, .38f, .58f, .7f),
        ))
        Look.Expired -> Character(.78f, listOf(1.02f, 1.01f, .95f), curves = listOf(
            listOf(.2f, .33f, .54f, .75f, .88f), listOf(.1f, .27f, .53f, .75f, .87f), listOf(.17f, .31f, .46f, .57f, .65f),
        ))
    }
}

internal val Look.character: Character get() = characters.getValue(this)

/** Shapes of the [scene][drawScene], on a sheet of 100 by 100. */
private object SceneShapes {
    val far = Mark(Color(0xFF6B7F93), "M0 60 16 47 29 55 47 38 63 54 78 44 100 58V100H0z")
    val near = Mark(Color(0xFF4C6B3C), "M0 72q22-14 48-5t52-7v40H0z")
    val water = Mark(Color(0xFF3E7FA6), "M0 84q20-5 44-1t56-3v20H0z")
    val house = Mark(Color(0xFFB4442F), "M22 58h26v23H22z")
    val gable = Mark(Color(0xFF3A2B2A), "M18 59 35 45 52 59z")
    val windows = Mark(Color(0xFFFFD98C), "M27 64h6v7h-6zM37 64h6v7h-6z")
    val all = listOf(far, near, water, house, gable, windows)
}

private val duskTop = Color(0xFF35608F)
private val duskLow = Color(0xFFF0BE8C)
private val sun = Color(0xFFFFF3D2)

/** A made-up evening at a lake, which shows what a film, a lens or a frame does. [alpha] is for laying it over itself. */
internal fun DrawScope.drawScene(film: Character, alpha: Float = 1f) {
    if (size.isEmpty()) return // There is no gradient without a radius.
    drawRect(Brush.verticalGradient(0f to film.of(duskTop), .62f to film.of(duskLow)), alpha = alpha)
    val center = Offset(size.width * .7f, size.height * .33f)
    val reach = size.minDimension
    film.halo?.let { halo ->
        val glow = Brush.radialGradient(listOf(halo.copy(alpha = .75f), Color.Transparent), center, reach * .32f)
        drawCircle(glow, reach * .32f, center, alpha)
    }
    drawCircle(film.of(sun), reach * .085f, center, alpha)
    withTransform({ scale(size.width / 100, size.height / 100, Offset.Zero) }) {
        for (shape in SceneShapes.all) drawPath(shape.path, film.of(shape.color), alpha)
    }
}

/** Colours that people know, to see what becomes of them: skin, red, green, blue and three greys. */
private val patches = listOf(0xFFE0AC8A, 0xFFC8322B, 0xFF3F9A4B, 0xFF2F5FC0, 0xFFE8E8E8, 0xFF808080, 0xFF1C1C1C).map(::Color)

/** The sample of a film: the [scene][drawScene] above a row of test colours. */
internal fun DrawScope.drawSample(look: Look) {
    val film = look.character
    val strip = size.height * .12f
    clipRect(bottom = size.height - strip) {
        inset(0f, 0f, 0f, strip) { drawScene(film) }
    }
    val width = size.width / patches.size
    patches.forEachIndexed { at, patch ->
        // A little wider, or the sky could show through between two of them.
        drawRect(film.of(patch), Offset(at * width, size.height - strip), Size(width + 1, strip))
    }
}
