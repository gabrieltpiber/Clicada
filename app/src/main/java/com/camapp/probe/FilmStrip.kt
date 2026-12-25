package com.camapp.probe

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.camapp.probe.queue.QueueFrame

private const val RECENT = 6

/** The last few [frames], newest first as on the roll. */
@Composable
internal fun FilmStrip(frames: List<QueueFrame>, enabled: Boolean, open: (QueueFrame) -> Unit) {
    if (frames.isEmpty()) return
    LazyRow(
        Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = gutter),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // Without keys, a new photo shows up at the start instead of beyond the edge.
        items(frames.take(RECENT)) { frame ->
            StripFrame(frame, enabled && frame.openable) { open(frame) }
        }
    }
}

@Composable
private fun StripFrame(frame: QueueFrame, enabled: Boolean, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier
            .clip(MaterialTheme.shapes.small)
            .clickable(enabled, onClickLabel = "Open in the darkroom", role = Role.Button, onClick = open)
            .padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Thumbnail(frame.scan, Modifier.size(64.dp, 48.dp).clip(MaterialTheme.shapes.extraSmall))
        Text(frame.label, style = MaterialTheme.typography.labelMedium)
        Text(
            frame.state,
            color = if (frame.troubled) colors.error else colors.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}
