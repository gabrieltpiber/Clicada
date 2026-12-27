package com.camapp.probe

import com.camapp.probe.queue.replaceDurably
import com.camapp.probe.queue.syncDirectory
import com.camapp.probe.render.CameraKit
import com.camapp.probe.render.Look
import java.io.File
import java.io.IOException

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
        file.replaceDurably(look.name.toByteArray(), syncDirectory)
    }
}

/** The camera that new photos are taken with, as the user last set it. Works like [NewPhotoLook]. */
internal class NewPhotoKit(
    private val file: File,
    private val syncDirectory: (File) -> Unit = File::syncDirectory,
) {
    /** The usual one if nothing was chosen yet, or nothing that can still be read. */
    fun read(): CameraKit = try {
        parseKit(file.readText()) ?: CameraKit()
    } catch (_: IOException) {
        CameraKit()
    }

    /** See [NewPhotoLook.write]. */
    fun write(kit: CameraKit) = file.replaceDurably(kit.format().toByteArray(), syncDirectory)
}
