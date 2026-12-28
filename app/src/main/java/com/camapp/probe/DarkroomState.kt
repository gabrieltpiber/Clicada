package com.camapp.probe

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import com.camapp.probe.Negatives.Negative

internal sealed interface Scan {
    /** On its way. Each render has one of its own, so what a dropped one still reports never shows. */
    class Developing(progress: RenderProgressState? = null) : Scan {
        /** How far the render is, or null before the first band. */
        var progress by mutableStateOf(progress)
    }

    class Ready(
        val recipe: Recipe,
        val preview: ImageBitmap,
        val width: Int,
        val height: Int,
        val jpeg: ByteArray,
    ) : Scan {
        /** Whether Gallery has this very render, as far as the darkroom has found out. */
        var saved by mutableStateOf(false)
    }

    /** The [reason] is for the user, and can be that the original is gone. */
    class Failed(val reason: String, val originalMissing: Boolean = false) : Scan
}

/**
 * An open negative and how its [recipe] is coming out. [finished] is the last scan of it that was
 * ready, which may have used another recipe.
 */
internal class Frame(val negative: Negative, val recipe: Recipe, val scan: Scan, val finished: Scan.Ready?) {
    /** The photo to look at, if any. After a failure there is none, as the failure takes its place. */
    val shown: Scan.Ready? get() = finished.takeIf { scan !is Scan.Failed }

    /** Whether all of it is being developed with grain, which takes longer than anything else. */
    val growingGrain: Boolean get() = scan is Scan.Developing && recipe.grain

    /**
     * Whether the rest of the frame waits while the [GrainInspector] is open, which would have to wait for all the grain
     * otherwise. It needs a photo to look at for that.
     */
    val yieldsToInspector: Boolean get() = growingGrain && shown != null
}

/** What a screen's status line reports: the task it is running, or how its last one went. */
internal sealed interface Status {
    val text: String
}

internal enum class Task(override val text: String) : Status {
    Import("Copying and checking the file…"),
    SaveJpeg("Saving JPEG…"),
    ExportOriginal("Copying the original…"),
    Delete("Deleting the photo…"),
}

internal class Notice(override val text: String, val failed: Boolean = false) : Status
