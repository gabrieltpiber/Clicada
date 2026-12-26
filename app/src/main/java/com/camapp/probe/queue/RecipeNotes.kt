package com.camapp.probe.queue

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

private const val EXTENSION = "recipe"

/** The last line of a note. Without it, the note was only half written. */
private const val END = "\nend"

/**
 * What new originals are to be developed with, each in a small file beside its original in [originals].
 * Whoever commits an original writes its note first, so that not even a crash in between separates the
 * two. The [FrameQueue] removes a note once the frame of that original has the recipe.
 *
 * [syncDirectory] makes a new file in a directory last, which takes Android.
 */
internal class RecipeNotes(
    private val originals: File,
    private val syncDirectory: (File) -> Unit = File::syncDirectory,
) {
    /** Call while [original] still is a file of the same name that ends in .part, or [sweep] may take the note away. */
    fun write(original: File, recipe: String) {
        FileOutputStream(noteOf(original)).use {
            it.write((recipe + END).toByteArray())
            it.fd.sync()
        }
        syncDirectory(originals)
    }

    /** Null if there is no whole note that can be read. */
    fun find(original: File): String? = try {
        noteOf(original).readText().takeIf { it.endsWith(END) }?.removeSuffix(END)
    } catch (_: IOException) {
        null
    }

    /** Doesn't fail, as [sweep] gets what stays behind. */
    fun forget(original: File) {
        noteOf(original).delete()
    }

    /** Removes the notes that nobody will ask for: those of the [registered] originals, and of none at all. */
    fun sweep(registered: Set<String>) {
        for (note in originals.listFiles { file -> file.extension == EXTENSION }.orEmpty()) {
            val name = note.nameWithoutExtension
            // In this order, as an original that is being committed right now turns from one into the other.
            val exists = File(originals, "$name.part").exists() || File(originals, "$name.dng").exists()
            if (!exists || "$name.dng" in registered) note.delete()
        }
    }

    private fun noteOf(original: File) = File(originals, "${original.nameWithoutExtension}.$EXTENSION")
}
