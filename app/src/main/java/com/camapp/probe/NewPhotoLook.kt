package com.camapp.probe

import com.camapp.probe.queue.syncDirectory
import com.camapp.probe.render.Look
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * The look that new photos start with, as the user last chose it. The [file] holds its name and nothing
 * else, and is there whole or not at all. Looks go by their name, as in a [Recipe]. [syncDirectory] makes
 * a rename in a directory last, which takes Android.
 */
internal class NewPhotoLook(
    private val file: File,
    private val syncDirectory: (File) -> Unit = File::syncDirectory,
) {
    /** The [factoryLook] if nothing was chosen yet, or nothing that can still be read and picked. */
    fun read(): Look = try {
        val name = file.readText()
        Look.entries.find { it.offered && it.name == name } ?: factoryLook
    } catch (_: IOException) {
        factoryLook
    }

    /**
     * Once this returns, not even a power cut undoes it. Throws an IOException if storage fails, and then
     * the file still has the last choice or this one.
     */
    fun write(look: Look) {
        require(look.offered) { "${look.label} can't be picked any more." }
        val unfinished = File("${file.path}.part")
        try {
            FileOutputStream(unfinished).use {
                it.write(look.name.toByteArray())
                it.fd.sync()
            }
            Files.move(unfinished.toPath(), file.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
            syncDirectory(file.absoluteFile.parentFile)
        } finally {
            unfinished.delete()
        }
    }
}
