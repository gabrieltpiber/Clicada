package com.camapp.probe

import com.camapp.probe.queue.OldRecipes
import java.io.File
import java.io.IOException

/**
 * How each negative was last developed, as versions without a queue kept it: in small files of its
 * own. The queue takes them over when it first sees a negative, and nothing writes them any more.
 */
internal class Recipes(private val directory: File) : OldRecipes {
    /** Null if nothing was saved for [original], or nothing that can still be read. */
    override fun find(original: File): String? = try {
        Recipe.parse(File(directory, "${original.nameWithoutExtension}.recipe").readText())?.format()
    } catch (_: IOException) {
        null
    }

    override fun clear() {
        directory.deleteRecursively()
    }
}
