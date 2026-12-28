package com.camapp.probe.queue

import java.io.File
import java.util.zip.CRC32

private const val HEADER = "CamApp queue 2"
private const val FIELDS = 9

/** From before the first recipe of a frame was kept, which was the last field to be added. */
private const val OLD_HEADER = "CamApp queue 1"

/** What the [QueueDatabase] says that nobody could work out again without it. */
internal data class QueueSnapshot(
    /** The highest number that a frame ever had, even if that has been deleted. */
    val last: Long = 0,
    val paused: Boolean = false,
    /** In the order that they are to be developed. */
    val frames: List<FrameSnapshot> = emptyList(),
)

/** See [FrameRow]. Without a [scan], or if its files are gone, the frame is to be developed again. */
internal data class FrameSnapshot(
    val number: Long,
    val file: String,
    val modified: Long,
    val size: Long,
    val recipe: String,
    val state: State,
    val scan: ScanSnapshot?,
    val firstRecipe: String = recipe,
) {
    enum class State { Unfinished, Ready, Deleting }
}

/** Its size isn't here, as the files tell. */
internal data class ScanSnapshot(val id: String, val recipe: String)

internal fun FrameRow.toSnapshot() = FrameSnapshot(
    number = number,
    file = file,
    modified = modified,
    size = size,
    recipe = recipe,
    state = when {
        deleting -> FrameSnapshot.State.Deleting
        stage == Stage.Ready -> FrameSnapshot.State.Ready
        else -> FrameSnapshot.State.Unfinished
    },
    scan = scan?.let { ScanSnapshot(it.id, it.recipe) },
    firstRecipe = firstRecipe ?: recipe,
)

/** The row that this was made of, but at [position], and with the [found] scan if its files are still there. */
internal fun FrameSnapshot.toRow(position: Long, found: ScanRow?) = FrameRow(
    number = number,
    file = file,
    modified = modified,
    size = size,
    recipe = recipe,
    position = position,
    stage = if (state == FrameSnapshot.State.Ready && found != null) Stage.Ready else Stage.Waiting,
    deleting = state == FrameSnapshot.State.Deleting,
    firstRecipe = firstRecipe,
    scan = found,
)

/**
 * A copy of the [QueueSnapshot] in a small text [file] beside the database, in case that gets corrupt or lost.
 * It is there whole or not at all, and ends in a checksum, as whatever damaged the database may have hit it too.
 *
 * Not safe to use from several threads at once. [syncDirectory] is for [replaceDurably].
 */
internal class QueueBackup(
    private val file: File,
    private val syncDirectory: (File) -> Unit = File::syncDirectory,
) {
    /** What the [file] has, as far as that is known. */
    private var kept: QueueSnapshot? = null

    /**
     * Null if there is no backup yet, or it is damaged. Throws an IOException if it is there but can't be read
     * right now, as that must not count as having none.
     */
    fun read(): QueueSnapshot? {
        kept = if (file.exists()) parse(file.readText()) else null
        return kept
    }

    /** Does nothing if the [file] has it already, or there is nothing worth keeping yet. */
    fun write(snapshot: QueueSnapshot) {
        if (snapshot == (kept ?: QueueSnapshot())) return
        kept = null // Unknown, if this fails.
        file.absoluteFile.parentFile?.mkdirs()
        file.replaceDurably(format(snapshot).toByteArray(), syncDirectory)
        kept = snapshot
    }

    private fun format(snapshot: QueueSnapshot): String {
        val body = buildString {
            append("$HEADER\n${snapshot.last}\n${snapshot.paused}\n")
            for (frame in snapshot.frames) {
                val fields = with(frame) {
                    listOf(
                        "$number", file, "$modified", "$size", state.name, recipe,
                        scan?.id.orEmpty(), scan?.recipe.orEmpty(), firstRecipe,
                    )
                }
                append(fields.joinToString("\t") { it.escaped() }).append('\n')
            }
        }
        return body + checksum(body)
    }

    private fun parse(text: String): QueueSnapshot? {
        val body = text.substring(0, text.lastIndexOf('\n') + 1)
        if (text.substring(body.length) != checksum(body)) return null
        val lines = body.removeSuffix("\n").split('\n')
        if (lines.size < 3) return null
        val fields = when (lines[0]) {
            HEADER -> FIELDS
            OLD_HEADER -> FIELDS - 1
            else -> return null
        }
        return try {
            QueueSnapshot(lines[1].toLong(), lines[2].toBooleanStrict(), lines.drop(3).map { parseFrame(it, fields) })
        } catch (_: IllegalArgumentException) { // Including a NumberFormatException.
            null
        }
    }

    private fun parseFrame(line: String, count: Int): FrameSnapshot {
        val fields = line.split('\t').map { it.unescaped() }
        require(fields.size == count) { "Not a frame." }
        return FrameSnapshot(
            number = fields[0].toLong(),
            file = fields[1],
            modified = fields[2].toLong(),
            size = fields[3].toLong(),
            state = FrameSnapshot.State.valueOf(fields[4]),
            recipe = fields[5],
            scan = if (fields[6].isEmpty()) null else ScanSnapshot(fields[6], fields[7]),
            firstRecipe = fields.getOrElse(8) { fields[5] }, // The closest that an old backup has.
        )
    }
}

private fun checksum(body: String) = CRC32().apply { update(body.toByteArray()) }.value.toString(16)

/** A recipe has several lines, and here it has to fit in a field of one. */
private fun String.escaped() = replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")

private fun String.unescaped() = Regex("""\\(.)""").replace(this) {
    when (val code = it.groupValues[1]) {
        "t" -> "\t"
        "n" -> "\n"
        else -> code
    }
}
