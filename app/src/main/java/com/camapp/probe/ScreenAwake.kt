package com.camapp.probe

import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect

/**
 * Has the screen stay on for [window] as long as [keepOn] is true and this is composed.
 *
 * Android ignores the flag while the window is off screen, where nothing here recomposes to clear it.
 */
@Composable
internal fun KeepScreenOn(window: Window, keepOn: Boolean) {
    DisposableEffect(window, keepOn) {
        if (keepOn) window.addFlags(FLAG_KEEP_SCREEN_ON)
        onDispose { if (keepOn) window.clearFlags(FLAG_KEEP_SCREEN_ON) }
    }
}
