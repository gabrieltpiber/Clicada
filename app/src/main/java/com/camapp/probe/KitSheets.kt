package com.camapp.probe

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.camapp.probe.render.Aspect
import com.camapp.probe.render.FilmBody
import com.camapp.probe.render.Look
import com.camapp.probe.render.Optic

// Whoever shows one of these sheets closes it too, also after a choice, unless that leaves more to choose. They are laid
// out by the room that they get, so landscape is only about the shape of the photos.

/** Covers what is behind it, also for touches. The [content] gets whether it is wider than high, and its height. */
@Composable
private fun KitSheetFrame(
    title: String,
    subtitle: String,
    onClose: () -> Unit,
    modifier: Modifier,
    content: @Composable BoxScope.(wide: Boolean, height: Dp) -> Unit,
) = FixedLettering(1.3f) {
    Column(
        modifier
            .fillMaxSize()
            .background(TactilePalette.bodyBg)
            .pointerInput(Unit) {}
            .semantics { paneTitle = title },
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp),
            Arrangement.spacedBy(14.dp),
            Alignment.CenterVertically,
        ) {
            Text(title, Modifier.semantics { heading() }, color = TactilePalette.paper, fontSize = 22.sp,
                fontWeight = FontWeight.Light)
            Text(subtitle, Modifier.weight(1f), color = TactilePalette.dim, fontSize = 14.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Box(
                Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClose).padding(horizontal = 18.dp),
                Alignment.Center,
            ) { Text("Close", color = TactilePalette.paper, fontSize = 15.sp, fontWeight = FontWeight.Medium) }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) { content(maxWidth > maxHeight, maxHeight) }
    }
}

private val optionUp = Brush.verticalGradient(listOf(Color(0xFF1C1D1D), Color(0xFF121212)))
private val optionChosen = Brush.verticalGradient(listOf(Color(0xFF2C2C2C), Color(0xFF1B1B1B)))

/** The place of one body, aspect or lens in its sheet. The chosen one has a line under it. */
@Composable
private fun Modifier.kitOption(chosen: Boolean, choose: () -> Unit): Modifier {
    val view = LocalView.current
    return background(if (chosen) optionChosen else optionUp)
        .drawBehind {
            if (!chosen) return@drawBehind
            val line = 3.dp.toPx()
            drawRect(TactilePalette.orange, Offset(0f, size.height - line), Size(size.width, line))
        }
        .selectable(chosen, role = Role.RadioButton) {
            view.thud()
            choose()
        }
}

/** With [oneLine], here and in [OptionDetail], it never breaks, for places too narrow to do so between words. */
@Composable
private fun OptionName(name: String, chosen: Boolean, oneLine: Boolean = false) = Text(
    name,
    color = if (chosen) TactilePalette.orangeGlow else TactilePalette.paper,
    fontSize = 17.sp,
    lineHeight = 22.sp,
    fontWeight = FontWeight.Medium,
    softWrap = !oneLine,
    maxLines = if (oneLine) 1 else Int.MAX_VALUE,
)

@Composable
private fun OptionDetail(text: String, align: TextAlign = TextAlign.Start, oneLine: Boolean = false) = Text(
    text,
    color = Color(0xFFC3BFB8),
    fontSize = if (oneLine) 12.sp else 13.5.sp,
    lineHeight = 18.sp,
    textAlign = align,
    softWrap = !oneLine,
    maxLines = if (oneLine) 1 else Int.MAX_VALUE,
)

/** Shares out [height] to rows of so many [columns]. If that leaves less than [lowest] for each, they scroll. */
@Composable
private fun <T> Options(
    options: List<T>,
    columns: Int,
    height: Dp,
    lowest: Dp,
    option: @Composable (T, Modifier) -> Unit,
) {
    val rows = options.chunked(columns)
    val share = maxOf(height / rows.size, lowest)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).selectableGroup()) {
        for (row in rows) {
            Row(Modifier.fillMaxWidth().height(share).padding(bottom = 1.dp), Arrangement.spacedBy(1.dp)) {
                for (each in row) option(each, Modifier.weight(1f).fillMaxHeight())
            }
        }
    }
}

private val Aspect.cue: String
    get() = when (this) {
        Aspect.Full -> "No cut"
        Aspect.ThreeTwo -> "Classic"
        Aspect.FourFive -> "Print"
        Aspect.Square -> "Square"
        Aspect.Wide -> "Wide"
    }

private val FilmBody.gauge: String
    get() = when (this) {
        FilmBody.Super16 -> "16 mm cinema"
        FilmBody.HalfFrame -> "Half-frame 35 mm"
        FilmBody.FullFrame -> "Full-frame 35 mm"
        FilmBody.MediumFormat -> "120 medium format"
    }

private val FilmBody.texture: String
    get() = when (this) {
        FilmBody.Super16 -> "Coarse grain"
        FilmBody.HalfFrame -> "Visible grain"
        FilmBody.FullFrame -> "Fine grain"
        FilmBody.MediumFormat -> "Barely any grain"
    }

private val Optic.rendering: String
    get() = when (this) {
        Optic.Standard -> "Crisp to the corners"
        Optic.SoftFocus -> "Glow around the light"
        Optic.VintageCompact -> "Warm, with darker corners"
        Optic.PlasticGlass -> "Clear centre, smeared edges"
    }

/** What a picture can be cut to, side by side. [landscape] and [sensorAspect] are as in [Aspect.ratio]. */
@Composable
private fun AspectRow(
    selected: Aspect,
    landscape: Boolean,
    sensorAspect: Float,
    wide: Boolean,
    choose: (Aspect) -> Unit,
) = Row(
    Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(bottom = 3.dp).selectableGroup(),
    Arrangement.spacedBy(1.dp),
) {
    for (aspect in Aspect.entries) {
        val chosen = aspect == selected
        val ink = if (chosen) TactilePalette.orangeGlow else TactilePalette.dim
        val option = Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp).kitOption(chosen) { choose(aspect) }
            .padding(horizontal = 2.dp, vertical = 5.dp)
        if (wide) {
            Row(option, Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
                AspectIcon(aspect, landscape, sensorAspect, ink, Modifier.size(24.dp))
                Column {
                    OptionName(aspect.label, chosen, oneLine = true)
                    OptionDetail(aspect.cue, oneLine = true)
                }
            }
        } else {
            Column(option, Arrangement.Center, Alignment.CenterHorizontally) {
                AspectIcon(aspect, landscape, sensorAspect, ink, Modifier.padding(vertical = 3.dp).size(24.dp))
                OptionName(aspect.label, chosen, oneLine = true)
                OptionDetail(aspect.cue, oneLine = true)
            }
        }
    }
}

/**
 * The film, and above it the [aspect] that pictures are cut to, which goes with any film. Calls [onChooseBody] with the
 * body that is tapped, even if it is the [selected] one, and [onChooseAspect] in the same way. The sheet is meant to
 * stay open after an aspect, so that both can be chosen in one go. [landscape] and [sensorAspect] are as in
 * [Aspect.ratio].
 */
@Composable
internal fun BodyChooserSheet(
    selected: FilmBody,
    aspect: Aspect,
    subtitle: String,
    landscape: Boolean,
    sensorAspect: Float,
    onChooseBody: (FilmBody) -> Unit,
    onChooseAspect: (Aspect) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) = KitSheetFrame("Body", subtitle, onClose, modifier) { wide, _ ->
    Column {
        AspectRow(aspect, landscape, sensorAspect, wide, onChooseAspect)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            FilmBodies(selected, aspect, landscape, sensorAspect, wide, maxHeight, onChooseBody)
        }
    }
}

@Composable
private fun FilmBodies(
    selected: FilmBody,
    aspect: Aspect,
    landscape: Boolean,
    sensorAspect: Float,
    wide: Boolean,
    height: Dp,
    choose: (FilmBody) -> Unit,
) {
    // Room for the lettering, even if two lines of it have to wrap.
    val lowest = (if (wide) 176.dp else 116.dp) * LocalDensity.current.fontScale.coerceAtLeast(1f)
    Options(FilmBody.entries, columns = if (wide) 4 else 1, height, lowest) { body, place ->
        val option = place.kitOption(body == selected) { choose(body) }
        val text: @Composable (Modifier) -> Unit = {
            Column(it) {
                OptionName(body.label, body == selected)
                OptionDetail(body.gauge)
                OptionDetail(body.texture)
            }
        }
        if (wide) {
            Column(option.padding(top = 8.dp, bottom = 10.dp)) {
                FilmStripArt(body, aspect, landscape, sensorAspect, Modifier.fillMaxWidth().weight(1f))
                text(Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp))
            }
        } else {
            Row(option.padding(end = 12.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
                val art = Modifier.weight(.7f).fillMaxHeight().padding(vertical = 10.dp)
                FilmStripArt(body, aspect, landscape, sensorAspect, art)
                text(Modifier.weight(1f).padding(vertical = 8.dp))
            }
        }
    }
}

/** Calls [onChoose] with the lens that is tapped, even if it is the [selected] one. */
@Composable
internal fun LensChooserSheet(
    selected: Optic,
    subtitle: String,
    @Suppress("UNUSED_PARAMETER") landscape: Boolean, // Every sheet gets it, but a lens is as round either way.
    onChoose: (Optic) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) = KitSheetFrame("Lens", subtitle, onClose, modifier) { wide, height ->
    Options(Optic.entries, columns = if (wide) 4 else 2, height, lowest = 190.dp) { optic, place ->
        val chosen = optic == selected
        Column(
            place.kitOption(chosen) { onChoose(optic) }.padding(horizontal = 6.dp, vertical = 10.dp),
            Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
            Alignment.CenterHorizontally,
        ) {
            BoxWithConstraints(Modifier.weight(1f, fill = false)) {
                val side = minOf(maxWidth, maxHeight - 10.dp, 164.dp).coerceAtLeast(0.dp)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Canvas(Modifier.size(10.dp)) {
                        val mark = if (chosen) Color(0xFFFF6A35) else Color(0xFF5D5650)
                        drawPointer(mark, Offset(size.width / 2, 0f), 10.dp, 8.dp)
                    }
                    LensBarrel(optic, Modifier.size(side))
                }
            }
            OptionName(optic.label, chosen)
            OptionDetail(optic.rendering, TextAlign.Center)
        }
    }
}

/**
 * Works like [LensChooserSheet], for the looks on offer. With [requireReferenceConfirm], a tap first shows what the
 * film is like, and only loading it from there calls [onChoose].
 */
@Composable
internal fun FilmChooserSheet(
    selected: Look,
    subtitle: String,
    requireReferenceConfirm: Boolean,
    @Suppress("UNUSED_PARAMETER") landscape: Boolean, // As in LensChooserSheet.
    onChoose: (Look) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var reference by rememberSaveable { mutableStateOf<Look?>(null) }
    val shown = reference.takeIf { requireReferenceConfirm }
    BackHandler(enabled = shown != null) { reference = null }
    KitSheetFrame("Film", if (shown == null) subtitle else "Reference print", onClose, modifier) { wide, height ->
        val shelf = FilmShelf(wide, height, LocalDensity.current.fontScale)
        // Out here, so that the way back from a reference print leads to the same place on the shelf.
        // Turned over, the shelf has other rows, so it starts from the loaded film again.
        val place = rememberSaveable(shelf.columns, saver = shelf.placeSaver) { LazyGridState(shelf.firstShown(selected)) }
        if (shown == null) {
            FilmGrid(selected, shelf, place) { if (requireReferenceConfirm) reference = it else onChoose(it) }
        } else {
            ReferencePrint(shown, loaded = shown == selected, wide, back = { reference = null }) { onChoose(shown) }
        }
    }
}

/** How the cartons of [pickerLooks] stand in a sheet of this [height]. */
internal class FilmShelf(wide: Boolean, height: Dp, fontScale: Float) {
    /** Either way, they leave no row unfinished. */
    val columns = if (wide) 6 else 3
    val rows = (pickerLooks.size + columns - 1) / columns

    /** The height of a carton. They all fit without scrolling, unless that leaves too little for the lettering. */
    val share = maxOf((height - GAP * rows) / rows, 104.dp * fontScale.coerceAtLeast(1f))

    /** How many whole rows are in sight. There is no gap above the first, and none is needed under the last. */
    val rowsInSight = ((height + GAP) / (share + GAP)).toInt().coerceIn(1, rows)

    /**
     * The first carton to show, so that [selected] is in sight without scrolling. The rows from there on always fill
     * the sheet.
     */
    fun firstShown(selected: Look): Int {
        val row = pickerLooks.indexOf(selected).coerceAtLeast(0) / columns
        return (row - rowsInSight + 1).coerceIn(0, rows - rowsInSight) * columns
    }

    /**
     * Keeps a place on this shelf, also while the activity is made anew. One from a shelf with other [columns] is
     * dropped, as the same carton stands in another row there.
     */
    val placeSaver = Saver<LazyGridState, List<Int>>(
        save = { listOf(columns, it.firstVisibleItemIndex, it.firstVisibleItemScrollOffset) },
        restore = { (savedColumns, first, offset) ->
            if (savedColumns == columns) LazyGridState(first, offset) else null
        },
    )

    companion object {
        /** Between the cartons, and around them. */
        val GAP = 3.dp
    }
}

@Composable
private fun FilmGrid(selected: Look, shelf: FilmShelf, place: LazyGridState, choose: (Look) -> Unit) = LazyVerticalGrid(
    GridCells.Fixed(shelf.columns),
    Modifier.fillMaxSize().background(Color(0xFF151515)).selectableGroup(),
    place,
    contentPadding = PaddingValues(start = FilmShelf.GAP, end = FilmShelf.GAP, bottom = FilmShelf.GAP),
    verticalArrangement = Arrangement.spacedBy(FilmShelf.GAP),
    horizontalArrangement = Arrangement.spacedBy(FilmShelf.GAP),
) {
    items(pickerLooks) { look -> FilmOption(look, look == selected, Modifier.height(shelf.share)) { choose(look) } }
}

private val cartonBack = Brush.verticalGradient(listOf(Color(0xFF292A2A), Color(0xFF1A1A1A)))

@Composable
private fun FilmOption(look: Look, chosen: Boolean, modifier: Modifier, choose: () -> Unit) {
    val view = LocalView.current
    Column(
        modifier
            .clip(RoundedCornerShape(4.dp))
            .background(cartonBack)
            .selectable(chosen, role = Role.RadioButton) {
                view.thud()
                choose()
            }
            .padding(4.dp),
    ) {
        val edge = if (chosen) Modifier.border(3.dp, TactilePalette.orange) else Modifier.border(1.dp, Color.Black)
        FilmCarton(look, Modifier.fillMaxWidth().weight(1f).then(edge))
        val ink = if (chosen) TactilePalette.orangeGlow else TactilePalette.paper
        Text(look.label, Modifier.padding(start = 3.dp, top = 3.dp), color = ink, fontSize = 14.sp, lineHeight = 16.sp,
            fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(look.cue, Modifier.padding(start = 3.dp), color = TactilePalette.dim, fontSize = 13.sp, lineHeight = 16.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The art of a look's carton without its lettering, for places too small for that. */
@Composable
internal fun FilmCartonSwatch(look: Look, modifier: Modifier = Modifier) =
    Canvas(modifier) { drawCarton(look.carton, lettered = false) }

/** The number on a carton, as "01". A look that is no longer on offer has none. */
private val Look.cartonIndex: String get() = cartonNumber?.let { "%02d".format(it) } ?: "–"

/** The whole carton: its number, what is in it and what light that is for, over the art. */
@Composable
private fun FilmCarton(look: Look, modifier: Modifier) {
    val carton = look.carton
    Box(modifier.drawBehind {
        drawCarton(carton, lettered = true)
        // The lit left edge, and the side of the box in the shade.
        drawRect(Brush.horizontalGradient(0f to Color(0x4DFFFFFF), .04f to Color.Transparent))
        drawRect(Color.Black, Offset(size.width * .9f, 0f), Size(size.width * .1f, size.height), alpha = .34f)
    }) {
        Row(
            Modifier.fillMaxWidth(.88f).padding(start = 7.dp, top = 3.dp),
            Arrangement.SpaceBetween,
            Alignment.CenterVertically,
        ) {
            Text(look.cartonIndex, color = carton.ink, fontSize = 22.sp, lineHeight = 26.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(look.process, color = carton.ink, fontSize = 12.sp, lineHeight = 16.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
        }
        Text(
            look.balance,
            Modifier.align(Alignment.BottomStart).padding(5.dp)
                .background(carton.paper, RoundedCornerShape(3.dp)).padding(horizontal = 5.dp),
            color = carton.ink, fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
        )
    }
}

private val sheetGrey = Brush.verticalGradient(listOf(Color(0xFF202121), Color(0xFF141414)))

/** What to expect of a film before it is [loaded]. */
@Composable
private fun ReferencePrint(look: Look, loaded: Boolean, wide: Boolean, back: () -> Unit, load: () -> Unit) {
    val keys: @Composable (Modifier) -> Unit = { modifier ->
        Row(modifier.fillMaxWidth(), Arrangement.spacedBy(14.dp)) {
            PlateKey(KeyFinish.Camera, back, Modifier.weight(1f).height(52.dp)) { KeyWord("Back") }
            PlateKey(KeyFinish.Load, load, Modifier.weight(1.7f).height(52.dp)) {
                KeyWord(if (loaded) "Keep loaded" else "Load ${look.label}")
            }
        }
    }
    val sheet = Modifier.fillMaxSize().background(sheetGrey)
    if (wide) {
        Row(sheet.padding(horizontal = 18.dp, vertical = 10.dp), Arrangement.spacedBy(24.dp)) {
            SamplePrint(look, Modifier.fillMaxHeight().aspectRatio(.72f, matchHeightConstraintsFirst = true))
            Column(Modifier.weight(1f).fillMaxHeight()) {
                Row(Modifier.weight(1f), Arrangement.spacedBy(24.dp)) {
                    Cartridge(look, Modifier.width(84.dp).aspectRatio(CARTRIDGE.width / CARTRIDGE.height))
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) { FilmFacts(look) }
                }
                keys(Modifier.padding(top = 8.dp, bottom = 6.dp))
            }
        }
    } else {
        Column(sheet.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), Arrangement.spacedBy(18.dp)) {
                SamplePrint(look, Modifier.fillMaxWidth().aspectRatio(1.45f))
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    Cartridge(look, Modifier.width(96.dp).aspectRatio(CARTRIDGE.width / CARTRIDGE.height))
                    Column(Modifier.weight(1f)) { FilmFacts(look) }
                }
            }
            keys(Modifier.padding(top = 10.dp, bottom = 12.dp))
        }
    }
}

/** Says that it isn't a photo, as [drawSample] only comes close to what the engine does. */
@Composable
private fun SamplePrint(look: Look, modifier: Modifier) =
    Column(modifier.background(Color(0xFFF6F3EA)).padding(7.dp)) {
        Canvas(Modifier.fillMaxWidth().weight(1f)) { drawSample(look) }
        Text("Illustration, not a photo", Modifier.padding(top = 4.dp), color = Color(0xFF5A554C), fontSize = 11.sp,
            lineHeight = 13.sp, maxLines = 1)
    }

@Composable
private fun ColumnScope.FilmFacts(look: Look) {
    Text(look.label, Modifier.semantics { heading() }, color = TactilePalette.paper, fontSize = 30.sp, lineHeight = 36.sp,
        fontWeight = FontWeight.Light)
    Text(look.summary, Modifier.padding(top = 2.dp, bottom = 10.dp), color = Color(0xFFD8D4CD), fontSize = 16.sp,
        lineHeight = 21.sp)
    Fact("Light", look.light)
    Fact("Balance", look.balance)
}

@Composable
private fun Fact(name: String, value: String) = Row(
    Modifier.padding(bottom = 4.dp).semantics(mergeDescendants = true) {},
    Arrangement.spacedBy(8.dp),
) {
    Text(name, Modifier.width(58.dp), color = TactilePalette.brass, fontSize = 15.sp, lineHeight = 20.sp)
    Text(value, color = TactilePalette.paper, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
}

@Composable
private fun KeyWord(text: String) = Text(text, Modifier.padding(horizontal = 8.dp), color = LocalContentColor.current,
    fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)

/** The label of a look's carton around a 35 mm cartridge. */
@Composable
private fun Cartridge(look: Look, modifier: Modifier) = Box(modifier) {
    Canvas(Modifier.fillMaxSize()) { drawCartridge(look.carton) }
    Text(look.cartonIndex, Modifier.padding(start = 14.dp, top = 24.dp), color = look.carton.ink, fontSize = 20.sp,
        fontWeight = FontWeight.SemiBold)
}
