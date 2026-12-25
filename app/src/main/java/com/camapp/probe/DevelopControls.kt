package com.camapp.probe

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The space between the controls and the edges of the screen. */
internal val gutter = 16.dp

/** Lets two buttons share a row on a phone. */
internal val tightPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)

/**
 * Changes the [recipe] of the open photo. It stays enabled during development, since a change is how to
 * stop one. [opened] is what the adjustment panel shows, or null while it is closed.
 */
@Composable
internal fun DevelopControls(
    model: DarkroomModel,
    recipe: Recipe,
    opened: Parameter?,
    open: (Parameter?) -> Unit,
) {
    FilmPicker(recipe.look, model::choose)
    Column(
        Modifier.padding(horizontal = gutter).animateContentSize(tween(200)),
        Arrangement.spacedBy(8.dp),
    ) {
        TextRoom { room ->
            val adjust: @Composable (Modifier) -> Unit = { modifier ->
                AdjustButton(recipe, opened != null, modifier) {
                    open(if (opened == null) Parameter.Exposure else null)
                }
            }
            val grain: @Composable (Modifier) -> Unit = { modifier ->
                val running = model.frame?.let { it.scan == Scan.Developing && it.recipe.grain } == true
                GrainSwitch(recipe, running, model::setGrain, modifier)
            }
            if (room >= 280.dp) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    adjust(Modifier)
                    grain(Modifier.weight(1f))
                }
            } else {
                Column {
                    adjust(Modifier.fillMaxWidth())
                    grain(Modifier.fillMaxWidth())
                }
            }
        }
        if (opened != null) {
            AdjustmentPanel(recipe, opened, show = open, model::adjust, model::resetAdjustments)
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

/** Opens and closes the adjustment panel. It says so when there are adjustments that nobody can see. */
@Composable
private fun AdjustButton(recipe: Recipe, open: Boolean, modifier: Modifier, toggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    OutlinedButton(
        toggle,
        modifier.semantics {
            // Accessibility services could use these actions even while the button is disabled.
            if (recipe.film) {
                stateDescription = if (open) "Expanded" else "Collapsed"
                if (open) collapse { toggle(); true } else expand { toggle(); true }
            }
        },
        enabled = recipe.film,
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = if (recipe.adjusted) colors.primary else colors.onSurface,
        ),
        contentPadding = tightPadding,
    ) {
        Text(if (recipe.adjusted) "Adjusted" else "Adjust")
        Icon(
            chevron,
            contentDescription = null,
            Modifier.padding(start = 4.dp).size(18.dp).rotate(if (open) 180f else 0f),
        )
    }
}

/** [running] tells whether crystals are being developed right now. */
@Composable
private fun GrainSwitch(recipe: Recipe, running: Boolean, setGrain: (Boolean) -> Unit, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier
            .heightIn(min = 48.dp)
            .toggleable(recipe.grain, enabled = recipe.film, role = Role.Switch, onValueChange = setGrain),
        Arrangement.spacedBy(12.dp),
        Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Crystal grain", style = MaterialTheme.typography.titleSmall)
            Text(
                when {
                    !recipe.film -> "Only on film"
                    running -> "Turn it off to stop"
                    else -> "Can take minutes"
                },
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Switch(
            recipe.grain,
            onCheckedChange = null,
            enabled = recipe.film,
            colors = SwitchDefaults.colors(uncheckedTrackColor = colors.surfaceContainerHigh),
        )
    }
}
