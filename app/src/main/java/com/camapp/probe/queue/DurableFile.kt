package com.camapp.probe.queue

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * Gives this file other [contents]. Once this returns, not even a power cut undoes it. Throws an IOException if
 * storage fails, and then the file is whole all the same, with either the old contents or the new ones.
 *
 * [syncDirectory] makes a rename in a directory last, which takes Android.
 */
internal fun File.replaceDurably(contents: ByteArray, syncDirectory: (File) -> Unit) {
    val unfinished = File("$path.part")
    try {
        FileOutputStream(unfinished).use {
            it.write(contents)
            it.fd.sync()
        }
        Files.move(unfinished.toPath(), toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
        syncDirectory(absoluteFile.parentFile)
    } finally {
        unfinished.delete()
    }
}
