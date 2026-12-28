package com.camapp.probe

import com.camapp.probe.Negatives.Negative
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.queue.Stage
import com.camapp.probe.resources.Heat
import com.camapp.probe.resources.ResourceState

/** What the strip and the roll say about a frame. The number is the one it was shot with. */
internal val QueueFrame.label: String get() = frameLabel(number)

internal fun frameLabel(number: Long): String = "%03d".format(number)

internal val QueueFrame.state: String get() = if (originalMissing) "Missing" else stage.name

internal val QueueFrame.negative get() = Negative(original, modified, size)

/** Whether there is anything left to look at. */
internal val QueueFrame.openable get() = !originalMissing || scan != null

internal val QueueFrame.detail: String
    get() = when {
        originalMissing -> missingNote(savable = scan != null)
        stage == Stage.Failed -> listOfNotNull("Original safe. Couldn't develop.", failure).joinToString(" ")
        else -> "${if (negative.imported) "Imported" else "Captured"}   ·   ${size.megabytes}"
    }

/** What to say about a photo whose original is gone. It is [savable] if its finished scan is there. */
internal fun missingNote(savable: Boolean): String =
    if (savable) "Original unavailable. You can still save the JPEG." else "Original unavailable."

/** What to say while the photo to look at isn't there yet. */
internal fun patienceNote(missing: Boolean, grain: Boolean): String = when {
    missing -> "The original is no longer on this phone. Looking for the finished scan."
    grain -> "This can take minutes. Turn grain off or close the photo to stop."
    else -> "You can export the original while you wait."
}

/** What to say about [count] originals that storage keeps off the roll, or null if there are none. */
internal fun joiningNote(count: Int): String? = when (count) {
    0 -> null
    1 -> "The last photo is safe, but can't join the roll yet. Check free storage."
    else -> "$count photos are safe, but can't join the roll yet. Check free storage."
}

internal val Long.megabytes: String get() = "%.1f MB".format(this / 1e6)

internal val List<QueueFrame>.unfinished get() = any { it.stage == Stage.Waiting || it.stage == Stage.Developing }

/**
 * What to say about the queue as a whole, or null if there is nothing to know. A pause by the user goes
 * before heat, as the queue won't carry on by itself once the phone has cooled.
 */
internal fun queueNotice(
    frames: List<QueueFrame>,
    paused: Boolean,
    phone: ResourceState,
    problem: QueueProblem?,
): String? = when {
    problem != null -> problem.text
    !frames.unfinished -> null
    paused -> "Development is paused."
    phone.heat >= Heat.DevelopmentHeld -> "Development paused while your phone cools."
    phone.lowMemory -> "Development waits until more memory is free."
    else -> "Keep Clicada open to develop. Leaving pauses the queue."
}

/** Whether something went wrong with this frame that the user may want to look into. */
internal val QueueFrame.troubled get() = originalMissing || stage == Stage.Failed
