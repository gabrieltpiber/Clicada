package com.camapp.probe

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.Look
import kotlin.math.roundToInt

private val untouched = Adjustments()

/** What [Adjustments.AS_SHOT_BALANCE] is called. */
private const val AS_SHOT = "As shot"

/** One number of the [Adjustments], and the scale that sets it. */
internal enum class Parameter(
    val label: String,
    val range: ClosedFloatingPointRange<Float>,
    /** How many steps lead from one end of the scale to the other. */
    val steps: Int,
    /** How many of those lie between two marks. */
    stepsPerMark: Int,
) {
    Exposure("Exposure", Adjustments.STOPS, steps = 18, stepsPerMark = 3) {
        override fun of(adjustments: Adjustments, look: Look) = adjustments.stops
        override fun set(adjustments: Adjustments, value: Float, look: Look) = adjustments.copy(stops = value)
        override fun reset(adjustments: Adjustments) = adjustments.copy(stops = untouched.stops)
        override fun text(value: Float) = "${signed(value)} EV"
    },
    Balance("Balance", Adjustments.KELVIN.toFloats(), steps = 55, stepsPerMark = 5) {
        override fun of(adjustments: Adjustments, look: Look) =
            when (val kelvin = adjustments.kelvin) {
                // As shot has no temperature. The needle then rests where the film has its own.
                Adjustments.FILM_BALANCE, Adjustments.AS_SHOT_BALANCE ->
                    requireNotNull(look.kelvin) { "$look isn't film." }
                else -> kelvin
            }.toFloat()

        /** Leaves the film its own balance where that is what [value] is, so the next film keeps its own too. */
        override fun set(adjustments: Adjustments, value: Float, look: Look): Adjustments {
            val kelvin = value.roundToInt()
            return adjustments.copy(kelvin = if (kelvin == look.kelvin) Adjustments.FILM_BALANCE else kelvin)
        }

        override fun reset(adjustments: Adjustments) = adjustments.copy(kelvin = untouched.kelvin)
        override fun text(value: Float) = "${value.roundToInt()} K"
        override fun reading(adjustments: Adjustments, look: Look) =
            if (adjustments.kelvin == Adjustments.AS_SHOT_BALANCE) AS_SHOT else super.reading(adjustments, look)
    },
    Glow("Glow", Adjustments.GLOW, steps = 20, stepsPerMark = 5) {
        override fun of(adjustments: Adjustments, look: Look) = adjustments.glow
        override fun set(adjustments: Adjustments, value: Float, look: Look) = adjustments.copy(glow = value)
        override fun reset(adjustments: Adjustments) = adjustments.copy(glow = untouched.glow)
        override fun text(value: Float) = "${(value * 100).roundToInt()}%"
    },
    Shadows("Shadows", Adjustments.LIFT, steps = 40, stepsPerMark = 10) {
        override fun of(adjustments: Adjustments, look: Look) = adjustments.lift
        override fun set(adjustments: Adjustments, value: Float, look: Look) = adjustments.copy(lift = value)
        override fun reset(adjustments: Adjustments) = adjustments.copy(lift = untouched.lift)
        override fun text(value: Float) = signed(value)
    };

    /** Where [adjustments] put it on the scale for the film [look], which has a balance of its own. */
    abstract fun of(adjustments: Adjustments, look: Look): Float

    /** Changes it to [value] on the film [look]. */
    abstract fun set(adjustments: Adjustments, value: Float, look: Look): Adjustments
    abstract fun reset(adjustments: Adjustments): Adjustments
    abstract fun text(value: Float): String

    /** What [adjustments] make of it on the film [look], in words. Not everything has a place on the scale. */
    open fun reading(adjustments: Adjustments, look: Look) = text(of(adjustments, look))

    /** Where the marks are, from 0 at the start of the scale to 1 at its end. */
    val marks = (0..steps step stepsPerMark).map { it / steps.toFloat() }

    fun fraction(value: Float) = (value - range.start) / length

    /** The nearest position. The same one always gives the same bits, so equal recipes compare as equal. */
    fun snap(value: Float) = range.start + length * (fraction(value) * steps).roundToInt() / steps

    private val length get() = range.endInclusive - range.start
}

/**
 * Sets one [parameter] of a film's [recipe] at a time. The readings follow the slider, but [adjust] is
 * only called once it is let go, as every change develops the photo again.
 */
@Composable
internal fun AdjustmentPanel(
    recipe: Recipe,
    parameter: Parameter,
    show: (Parameter) -> Unit,
    adjust: (Adjustments) -> Unit,
    resetAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val current = recipe.adjustments
    var draft by remember(current) { mutableStateOf(current) }
    // Counts the taps on a button that sets a value. Each ends the drag that was under way.
    var picks by remember { mutableIntStateOf(0) }
    val endDrag = {
        picks++
        draft = current // What was dragged but not let go is dropped.
    }
    val pick = { picked: Adjustments ->
        endDrag()
        if (picked != current) adjust(picked)
    }
    val pickResetAll = {
        endDrag()
        resetAll()
    }
    Column(modifier, Arrangement.spacedBy(4.dp)) {
        TextRoom { room ->
            val readings: @Composable (Modifier) -> Unit = { group ->
                Column(group.selectableGroup()) {
                    for (row in Parameter.entries.chunked(if (room >= 230.dp) 4 else 2)) {
                        Row {
                            for (each in row) {
                                Option(each == parameter, { show(each) }, Modifier.weight(1f)) {
                                    Reading(each, draft, recipe.look)
                                }
                            }
                        }
                    }
                }
            }
            if (room >= 280.dp) {
                Row {
                    readings(Modifier.weight(4f))
                    ResetAll(recipe.adjusted, pickResetAll, Modifier.weight(1f))
                }
            } else {
                Column {
                    readings(Modifier)
                    ResetAll(recipe.adjusted, pickResetAll, Modifier.fillMaxWidth())
                }
            }
        }
        if (parameter == Parameter.Balance) {
            BalanceOptions(draft.kelvin, recipe.look) { pick(current.copy(kelvin = it)) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Each parameter has a slider of its own, so one never glides over from another's position.
            // A pick replaces the slider too, as a finger still on the old one would undo the pick.
            key(parameter, picks) {
                val picksBefore = picks
                Scale(
                    parameter,
                    parameter.of(draft, recipe.look),
                    reading = parameter.reading(draft, recipe.look),
                    rest = parameter.of(untouched, recipe.look),
                    // The old slider may still report until it is gone.
                    change = { if (picks == picksBefore) draft = parameter.set(draft, it, recipe.look) },
                    finish = { if (picks == picksBefore && draft != current) adjust(draft) },
                    Modifier.weight(1f),
                )
            }
            val reset = parameter.reset(current)
            TextButton({ pick(reset) }, enabled = reset != current) {
                Text("Reset", Modifier.semantics { contentDescription = "Reset ${parameter.label.lowercase()}" })
            }
        }
    }
}

/** The balances that take no scale. With a temperature from the scale, neither is selected. */
@Composable
private fun BalanceOptions(kelvin: Int, look: Look, pick: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.selectableGroup()) {
        for ((balance, name, source) in listOf(
            Triple(Adjustments.FILM_BALANCE, "Film default", Parameter.Balance.reading(untouched, look)),
            Triple(Adjustments.AS_SHOT_BALANCE, AS_SHOT, "From the camera"),
        )) {
            Option(kelvin == balance, { pick(balance) }, Modifier.weight(1f)) {
                Text(name, textAlign = TextAlign.Center, style = MaterialTheme.typography.titleSmall)
                Text(
                    source,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
    Text(
        "Or set ${Adjustments.KELVIN.first} to ${Adjustments.KELVIN.last} K on the scale.",
        color = colors.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}

/** A number and its name, like on the display of a camera. The number is amber once it was changed. */
@Composable
private fun Reading(parameter: Parameter, adjustments: Adjustments, look: Look) {
    val colors = MaterialTheme.colorScheme
    val changed = parameter.reset(adjustments) != adjustments
    Text(
        parameter.reading(adjustments, look),
        color = if (changed) colors.primary else colors.onSurface,
        softWrap = false,
        // Digits of the same width, or the number would shake while the slider moves.
        style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
    )
    Text(
        parameter.label,
        color = colors.onSurfaceVariant,
        softWrap = false,
        style = MaterialTheme.typography.labelMedium,
    )
}

@Composable
private fun ResetAll(enabled: Boolean, reset: () -> Unit, modifier: Modifier) {
    Column(
        modifier
            .heightIn(min = 48.dp)
            .clip(MaterialTheme.shapes.small)
            .clickable(enabled, role = Role.Button, onClick = reset)
            .alpha(if (enabled) 1f else .38f)
            .padding(vertical = 4.dp),
        Arrangement.Center,
        Alignment.CenterHorizontally,
    ) {
        Icon(resetArrow, contentDescription = null, Modifier.size(20.dp))
        Text("Reset all", softWrap = false, style = MaterialTheme.typography.labelMedium)
    }
}

/** A slider drawn like the scale of a light meter. An amber line runs from [rest] to the needle. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Scale(
    parameter: Parameter,
    value: Float,
    reading: String,
    rest: Float,
    change: (Float) -> Unit,
    finish: () -> Unit,
    modifier: Modifier,
) {
    val touch = remember { MutableInteractionSource() }
    val colors = MaterialTheme.colorScheme
    Slider(
        value = value,
        onValueChange = { change(parameter.snap(it)) },
        modifier = modifier.semantics {
            contentDescription = parameter.label
            stateDescription = reading
        },
        onValueChangeFinished = finish,
        interactionSource = touch,
        steps = parameter.steps - 1, // Here only the positions between both ends count.
        thumb = { SliderDefaults.Thumb(touch, thumbSize = DpSize(4.dp, 32.dp)) },
        track = {
            Canvas(Modifier.fillMaxWidth().height(20.dp)) {
                val middle = size.height / 2
                fun mark(at: Float, reach: Dp, color: Color) = drawLine(
                    color,
                    Offset(at * size.width, middle - reach.toPx()),
                    Offset(at * size.width, middle + reach.toPx()),
                    1.5.dp.toPx(),
                )
                drawLine(colors.outlineVariant, Offset(0f, middle), Offset(size.width, middle), 2.dp.toPx())
                for (at in parameter.marks) mark(at, 4.dp, colors.outlineVariant)
                val start = parameter.fraction(rest)
                mark(start, 8.dp, colors.onSurfaceVariant)
                drawLine(
                    colors.primary,
                    Offset(start * size.width, middle),
                    Offset(parameter.fraction(value) * size.width, middle),
                    4.dp.toPx(),
                )
            }
        },
        valueRange = parameter.range,
    )
}

private fun IntRange.toFloats() = first.toFloat()..last.toFloat()

private fun signed(number: Float) = if (number == 0f) "0" else "%+.1f".format(number).replace('-', '−')
