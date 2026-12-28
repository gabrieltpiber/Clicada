package com.camapp.probe

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.camapp.probe.render.GrainTexture
import kotlinx.coroutines.delay

/** The space between the controls and the edges of the screen. */
internal val gutter = 16.dp

/** How long a reset waits to be confirmed. Accessibility services can have it wait longer. */
private const val CONFIRM_MILLIS = 3_000L

/**
 * Changes the [recipe] of the open photo, except for what the print rail is for. It stays enabled during
 * development, since a change is how to stop one. While [open], it sets the [parameter] and the grain. Only film has
 * either, so there is nothing here for Neutral.
 */
@Composable
internal fun DevelopControls(
    model: DarkroomModel,
    recipe: Recipe,
    open: Boolean,
    parameter: Parameter,
    show: (Parameter) -> Unit,
) {
    Column(
        Modifier.padding(horizontal = gutter).fillMaxWidth().animateContentSize(tween(200)),
        Arrangement.spacedBy(8.dp),
    ) {
        if (open && recipe.film) {
            AdjustmentPanel(recipe, parameter, show, model::adjust, model::resetAdjustments)
            GrainSwitch(recipe.grain, model.frame?.growingGrain == true, model::setGrain, Modifier.fillMaxWidth())
            if (recipe.grain) TextureChoice(recipe.texture, model::setGrainTexture)
        }
    }
}

/**
 * Compares the print of the [recipe] with the original or goes back to that. Unless [adjusting] is null, as the
 * adjustments are on screen in any case, a key can [toggle] them.
 */
@Composable
internal fun PrintActions(model: DarkroomModel, recipe: Recipe, adjusting: Boolean?, toggle: () -> Unit) {
    val edited = isEdited(recipe, model.originalRecipe)
    val original: @Composable (Modifier) -> Unit = { OriginalKey(model, edited, it) }
    val others: @Composable RowScope.() -> Unit = {
        if (adjusting != null) AdjustKey(recipe, adjusting, toggle, Modifier.weight(1.25f))
        // Whatever else the user does means that the reset wasn't what they wanted.
        key(model.frame?.negative, recipe, adjusting, model.comparing) {
            ResetKey(edited, model::resetPrint, Modifier.weight(1f))
        }
    }
    TextRoom(Modifier.padding(horizontal = gutter, vertical = 8.dp)) { room ->
        if (room >= 280.dp) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                original(Modifier.weight(1.9f))
                others()
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                original(Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), content = others)
            }
        }
    }
}

/** Passes on the width there is for text, as it would be at the normal text size. */
@Composable
internal fun TextRoom(modifier: Modifier = Modifier, content: @Composable (Dp) -> Unit) {
    BoxWithConstraints(modifier.fillMaxWidth()) { content(maxWidth / LocalDensity.current.fontScale) }
}

/** One of several options. The [selected] one is framed. */
@Composable
internal fun Option(
    selected: Boolean,
    select: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    val frame = if (selected) {
        Modifier.background(colors.surfaceContainerHigh).border(2.dp, colors.primary, shape)
    } else {
        Modifier
    }
    Column(
        modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .then(frame)
            .selectable(selected, enabled, Role.RadioButton, onClick = select)
            .padding(vertical = 4.dp),
        Arrangement.Center,
        Alignment.CenterHorizontally,
        content,
    )
}

/** Opens and closes the adjustments, which only film has. It says so when there are some that nobody can see. */
@Composable
private fun AdjustKey(recipe: Recipe, open: Boolean, toggle: () -> Unit, modifier: Modifier) = DarkroomKey(
    if (recipe.adjusted) "Adjusted" else "Adjust",
    toggle,
    modifier.semantics {
        // Accessibility services could use these actions even while the key is disabled.
        if (recipe.film) {
            stateDescription = if (open) "Expanded" else "Collapsed"
            if (open) collapse { toggle(); true } else expand { toggle(); true }
        }
    },
    pressed = open,
    enabled = recipe.film,
    changed = recipe.adjusted,
) { color ->
    Icon(
        chevron,
        contentDescription = null,
        Modifier.padding(start = 2.dp).size(16.dp).rotate(if (open) 180f else 0f),
        tint = color,
    )
}

/**
 * Has the original on screen for as long as a finger is down, or from one [click] to the next where there is no
 * finger, as with a keyboard or a screen reader. [toggle] goes to the original and back, and [showing] tells
 * which it is, as the comparison can also end for another reason. A finger that comes down during a comparison with
 * Neutral ([comparingNeutral]) goes back to that with [compareNeutral].
 */
internal class OriginalHold(
    private val showing: () -> Boolean,
    private val comparingNeutral: () -> Boolean = { false },
    private val compareNeutral: () -> Unit = {},
    private val toggle: () -> Unit,
) {
    private var held = false
    private var fromNeutral = false

    fun press() {
        held = true
        fromNeutral = comparingNeutral()
        if (!showing()) toggle()
    }

    /** Also for a press that was cancelled. Without a press, nothing happens. */
    fun release() {
        if (!held) return
        held = false
        when {
            !showing() -> Unit
            fromNeutral -> compareNeutral()
            else -> toggle()
        }
    }

    /** A finger clicks too when it goes up, which has to come before its [release]. */
    fun click() {
        if (!held) toggle()
    }
}

@Composable
private fun OriginalKey(model: DarkroomModel, enabled: Boolean, modifier: Modifier) {
    val hold = remember(model) {
        OriginalHold(
            showing = { model.showingOriginal },
            comparingNeutral = { model.comparing && !model.showingOriginal },
            compareNeutral = model::compare,
            toggle = model::compareOriginal,
        )
    }
    val showing = model.showingOriginal
    DarkroomKey(
        "Hold for original",
        hold::click,
        modifier
            .semantics {
                stateDescription = if (showing) "Showing the original" else "Showing the print"
                onClick(if (showing) "Show the print" else "Show the original", action = null)
            }
            .pointerInput(hold, enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    // Before and after the key itself gets to see it, so that its click falls in between.
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    hold.press()
                    try {
                        do {
                            val event = awaitPointerEvent(PointerEventPass.Final)
                        } while (event.changes.any { it.pressed })
                    } finally {
                        hold.release()
                    }
                }
            },
        pressed = showing,
        enabled = enabled,
    )
}

/** Goes back to the original, but only with a second tap soon after the first. */
@Composable
private fun ResetKey(enabled: Boolean, reset: () -> Unit, modifier: Modifier) {
    var armed by remember { mutableStateOf(false) }
    val patience = LocalAccessibilityManager.current
        ?.calculateRecommendedTimeoutMillis(CONFIRM_MILLIS, containsText = true, containsControls = true)
        ?: CONFIRM_MILLIS
    LaunchedEffect(armed) {
        if (!armed) return@LaunchedEffect
        delay(patience)
        armed = false
    }
    val confirming = armed && enabled
    val shape = MaterialTheme.shapes.small
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .then(
                if (confirming) Modifier.background(TactilePalette.resetArmed)
                else Modifier.border(1.dp, Color.White.copy(alpha = .2f), shape),
            )
            .clickable(enabled, role = Role.Button) {
                if (armed) reset()
                armed = !armed
            }
            .semantics { if (confirming) liveRegion = LiveRegionMode.Polite },
        Alignment.Center,
    ) {
        Text(
            if (confirming) "Confirm" else "Reset",
            Modifier.padding(horizontal = 4.dp).semantics {
                contentDescription = if (confirming) "Confirm reset" else "Reset the print to the original"
            },
            color = when {
                !enabled -> TactilePalette.paper.copy(alpha = .5f)
                confirming -> Color.White
                else -> TactilePalette.paper
            },
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

/** Whether the film has [grain]. [running] tells whether crystals are being developed right now. */
@Composable
private fun GrainSwitch(grain: Boolean, running: Boolean, setGrain: (Boolean) -> Unit, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier
            .heightIn(min = 48.dp)
            .toggleable(grain, role = Role.Switch, onValueChange = setGrain),
        Arrangement.spacedBy(12.dp),
        Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Film grain", style = MaterialTheme.typography.titleSmall)
            Text(
                if (running) "Turn it off to stop" else "Can take minutes",
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Switch(
            grain,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(uncheckedTrackColor = colors.surfaceContainerHigh),
        )
    }
}

/** How the grain is made. */
@Composable
private fun TextureChoice(texture: GrainTexture, choose: (GrainTexture) -> Unit) {
    Row(Modifier.fillMaxWidth().selectableGroup(), Arrangement.spacedBy(8.dp)) {
        for (each in GrainTexture.entries) {
            Option(each == texture, { choose(each) }, Modifier.weight(1f)) {
                Text(
                    when (each) {
                        GrainTexture.Crystals -> "Crystals"
                        GrainTexture.Clouds -> "Soft clouds"
                    },
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}
