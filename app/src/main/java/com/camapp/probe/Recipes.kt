package com.camapp.probe

import com.camapp.probe.Negatives.Negative
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * Remembers how each negative was last developed, in small files of its own. The negatives
 * themselves are never touched. Reads and writes the disk, one call at a time.
 */
internal class Recipes(private val directory: File) {
    /** Null if nothing was saved for [negative], or nothing that can still be read. */
    fun find(negative: Negative): Recipe? = try {
        Recipe.parse(fileOf(negative).readText())
    } catch (_: IOException) {
        null
    }

    /**
     * Replaces what was saved for [negative], or fails with an IOException and leaves it as it was.
     * Grain is left out. It can take minutes, so a photo should never start on it just by being opened.
     */
    fun save(negative: Negative, recipe: Recipe) {
        Files.createDirectories(directory.toPath())
        val target = fileOf(negative)
        val temporary = File(directory, "${target.name}.part")
        try {
            FileOutputStream(temporary).use { stream ->
                stream.write(recipe.copy(grain = false).format().toByteArray())
                stream.fd.sync()
            }
            Files.move(temporary.toPath(), target.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
        } finally {
            temporary.delete() // Only still there after a failure.
        }
    }

    private fun fileOf(negative: Negative) = File(directory, "${negative.file.nameWithoutExtension}.recipe")
}
