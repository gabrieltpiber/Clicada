package com.camapp.probe

import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ExifInterface
import android.util.Size
import java.io.File
import java.io.FileOutputStream

internal class Negatives(private val directory: File) {
    data class Negative(val file: File, val modified: Long, val size: Long)

    fun hasRoom(size: Size) = directory.usableSpace > 2L * size.width * size.height + 16_777_216

    fun list(): List<Negative> = directory.listFiles { file -> file.extension == "dng" }
        .orEmpty().sortedByDescending { it.name }
        .map { Negative(it, it.lastModified(), it.length()) }

    fun save(profile: CameraProfile, result: TotalCaptureResult, image: Image, rotation: Int): File {
        val orientation = when (rotation) {
            0 -> ExifInterface.ORIENTATION_NORMAL
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> error("Unexpected rotation")
        }
        // The single writer owns all .part files, including leftovers after process death.
        directory.listFiles { file -> file.name.startsWith("CAM_") && file.extension == "part" }
            ?.forEach { it.delete() }
        check(hasRoom(Size(image.width, image.height)))
        val temporary = File.createTempFile("CAM_${System.currentTimeMillis()}_", ".part", directory)
        val target = File(directory, temporary.nameWithoutExtension + ".dng")
        try {
            DngCreator(profile.info, result).use { writer ->
                writer.setOrientation(orientation)
                FileOutputStream(temporary).use { stream ->
                    writer.writeImage(stream, image)
                    stream.fd.sync()
                }
            }
            check(temporary.length() > 0 && temporary.renameTo(target)) { "Could not finish DNG." }
            return target
        } finally {
            temporary.delete()
        }
    }
}
