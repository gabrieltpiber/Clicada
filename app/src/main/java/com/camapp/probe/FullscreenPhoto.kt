package com.camapp.probe

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.Window
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * The [shown] photo of the [frame] on the entire display, on black. It shares its [zoom] with the bench. A tap hides
 * the keys above it or brings them back, and they or the system's Back [exit].
 */
@Composable
internal fun FullscreenPhoto(
    frame: Frame,
    shown: Scan.Ready,
    showingOriginal: Boolean,
    zoom: Zoom,
    exit: () -> Unit,
) {
    var keys by rememberSaveable { mutableStateOf(true) }
    HideSystemBars()
    // Only here while this is, so it comes after the darkroom's own handler and goes first.
    BackHandler(onBack = exit)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val tapLabel = if (keys) "Hide controls" else "Show controls"
        // There is no caption here to say that this is the original.
        val description = frame.describe(shown, showingOriginal)
        ZoomablePhoto(shown.preview, description, zoom, Modifier.fillMaxSize(), tapLabel) { keys = !keys }
        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
            if (keys) {
                Row(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .background(TactilePalette.darkroomBg.copy(alpha = .75f), CircleShape),
                    Arrangement.spacedBy(4.dp),
                    Alignment.CenterVertically,
                ) {
                    if (zoom.zoomed) Box(Modifier.padding(start = 12.dp)) { FitChip(zoom) }
                    IconButton(exit) { Icon(collapse, "Exit fullscreen", tint = TactilePalette.paper) }
                }
            }
            if (showingOriginal) {
                // Announced too, as the original can get ready while this is open.
                val announced = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                OriginalTag(frame, Modifier.align(Alignment.BottomCenter).then(announced))
            }
        }
    }
}

/** Has the photo go without the status and navigation bars for as long as this is composed. A swipe shows them briefly. */
@Composable
private fun HideSystemBars() {
    val view = LocalView.current
    DisposableEffect(view) {
        val controller = view.context.findWindow()?.let { WindowCompat.getInsetsController(it, view) }
        val before = controller?.systemBarsBehavior
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
            if (before != null) controller.systemBarsBehavior = before
        }
    }
}

/** Null without an activity, such as in a preview. */
private tailrec fun Context?.findWindow(): Window? = when (this) {
    is Activity -> window
    is ContextWrapper -> baseContext.findWindow()
    else -> null
}
