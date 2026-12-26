package com.camapp.probe

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import com.camapp.probe.Negatives.Negative

internal sealed interface Scan {
    data object Developing : Scan
    class Ready(
        val recipe: Recipe,
        val preview: ImageBitmap,
        val width: Int,
        val height: Int,
        val jpeg: ByteArray,
    ) : Scan {
        /** Whether this very render was saved to Gallery. The user can have deleted it there since. */
        var saved by mutableStateOf(false)
    }
    class Failed(val reason: String) : Scan
}

/**
 * An open negative and how its [recipe] is coming out. [finished] is the last scan of it that was
 * ready, which may have used another recipe.
 */
internal class Frame(val negative: Negative, val recipe: Recipe, val scan: Scan, val finished: Scan.Ready?) {
    /** The photo to look at, if any. After a failure there is none, as the failure takes its place. */
    val shown: Scan.Ready? get() = finished.takeIf { scan !is Scan.Failed }

    /** Whether all of it is being developed crystal by crystal, which takes far longer than anything else. */
    val growingGrain: Boolean get() = scan == Scan.Developing && recipe.grain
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
