package com.camapp.probe

import com.camapp.probe.Negatives.Negative
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.queue.Stage
import com.camapp.probe.render.Aspect
import com.camapp.probe.render.FilmBody
import com.camapp.probe.resources.Heat
import com.camapp.probe.resources.ResourceState
import java.io.File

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

/**
 * What the roll shows of a frame, or will once it is developed. Only a scan can have crystals. Null if the recipe makes
 * no sense.
 */
internal val QueueFrame.print: Recipe?
    get() = Recipe.parse(scan?.recipe?.takeIf { stage == Stage.Ready || originalMissing } ?: recipe)

/** What to call a frame on the contact sheet beside its number: the look of a finished one, or else how far it is. */
internal val QueueFrame.summary: String
    get() = print?.look?.label?.takeIf { stage == Stage.Ready && !originalMissing } ?: state

/** What to call this film, and what its pictures are cut to if that is anything less than the [full][Aspect.Full] sensor. */
internal fun FilmBody.labelWith(aspect: Aspect): String =
    if (aspect == Aspect.Full) label else "$label · ${aspect.label}"

/** The camera that a frame looks taken with, or else its [detail]. Whatever went wrong matters more. */
internal val QueueFrame.particulars: String
    get() = print?.kit?.takeUnless { troubled }?.let { "${it.body.labelWith(it.aspect)}, ${it.optic.label}" } ?: detail

/** Whether a frame is no longer what it joined the roll as. */
internal val QueueFrame.edited: Boolean
    get() = print?.let { isEdited(it, original = Recipe.parse(firstRecipe)) } ?: false

/** Whether [recipe] makes another print than the [original]. Without knowing that one, nobody can tell. */
internal fun isEdited(recipe: Recipe, original: Recipe?): Boolean = original != null && recipe != original

/** What to say below the number of an open photo, or null as long as its [original] recipe isn't known. */
internal fun printStatus(recipe: Recipe, original: Recipe?): String? = when {
    original == null -> null
    isEdited(recipe, original) -> "Edited"
    else -> "As shot"
}

/**
 * The first frame that can be opened, going from that of [original] towards older ones, or towards [newer] ones.
 * Null if there is none, or if [original] isn't on the roll.
 */
internal fun List<QueueFrame>.neighbour(original: File, newer: Boolean): QueueFrame? {
    val here = indexOfFirst { it.original == original }
    if (here < 0) return null
    val ahead = if (newer) subList(0, here).asReversed() else subList(here + 1, size)
    return ahead.firstOrNull { it.openable }
}

/** How many photos are on the roll, or null if there are none. [roomy] also says how they are ordered. */
internal fun photoCount(count: Int, roomy: Boolean): String? = when {
    count == 0 -> null
    count == 1 -> "1 photo"
    roomy -> "$count photos, newest first"
    else -> "$count photos"
}

/**
 * What to say before the photo changes from the look [old], which can't be picked again. It is [recoverable] if the
 * photo was taken with it, as that is what a reset goes back to.
 */
internal fun replacementNote(old: String, recoverable: Boolean): String =
    if (recoverable) "You can no longer pick $old. Switching leaves it, but Reset can still bring back the original."
    else "You can no longer pick $old. If you switch, this photo can't go back to it."

/** What to say about a photo whose original is gone. It is [savable] if its finished scan is there. */
internal fun missingNote(savable: Boolean): String =
    if (savable) "Original unavailable. You can still save the JPEG." else "Original unavailable."

/** What to say while the photo to look at isn't there yet. */
internal fun patienceNote(missing: Boolean, grain: Boolean): String = when {
    missing -> "The original is no longer on this phone. Looking for the finished scan."
    grain -> "You can turn grain off or close the photo to stop."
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
    else -> "Keep clicada open to develop. Leaving pauses the queue."
}

/** Whether something went wrong with this frame that the user may want to look into. */
internal val QueueFrame.troubled get() = originalMissing || stage == Stage.Failed
