package com.camapp.probe

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.camapp.probe.render.Look

/** Fits all looks, or two actions, side by side. A Galaxy S23 has a little more in portrait. */
internal val sideBySide = 320.dp

/** Picks the open photo's recipe. It stays enabled during development, since a change is how to stop one. */
@Composable
internal fun DevelopControls(recipe: Recipe, choose: (Look) -> Unit, setGrain: (Boolean) -> Unit) {
    TextRoom { room ->
        val columns = when {
            room >= sideBySide -> 4
            room >= sideBySide / 2 -> 2
            else -> 1
        }
        Column(Modifier.selectableGroup(), Arrangement.spacedBy(4.dp)) {
            for (looks in Look.entries.chunked(columns)) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (look in looks) LookOption(look, look == recipe.look, Modifier.weight(1f)) { choose(look) }
                }
            }
        }
    }
    GrainSwitch(recipe, setGrain)
}

/** Passes on the width there is for text, as it would be at the normal text size. */
@Composable
internal fun TextRoom(content: @Composable (Dp) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) { content(maxWidth / LocalDensity.current.fontScale) }
}

@Composable
private fun LookOption(look: Look, selected: Boolean, modifier: Modifier, choose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(if (selected) colors.surfaceContainerHigh else Color.Transparent)
            .border(if (selected) 2.dp else 1.dp, if (selected) colors.primary else colors.outlineVariant, shape)
            .selectable(selected, role = Role.RadioButton, onClick = choose)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        Alignment.Center,
    ) {
        Text(
            look.label,
            color = if (selected) colors.primary else colors.onSurfaceVariant,
            fontWeight = if (selected) FontWeight.Bold else null,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

@Composable
private fun GrainSwitch(recipe: Recipe, setGrain: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(recipe.grain, enabled = recipe.film, role = Role.Switch, onValueChange = setGrain),
        Arrangement.spacedBy(16.dp),
        Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Crystal grain", style = MaterialTheme.typography.bodyLarge)
            Text(
                if (recipe.film) "Can take minutes. Turn it off to stop." else "Choose a film look to add grain.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Switch(recipe.grain, onCheckedChange = null, enabled = recipe.film)
    }
}
