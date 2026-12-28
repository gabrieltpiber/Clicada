package com.camapp.probe.image

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.Size
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * The full size of [jpeg], and a copy that is at most [maxEdge] pixels long. It is scaled while decoding, so it
 * never takes a full-size bitmap. Ask for a [software] one unless it is only drawn. Throws an IOException if
 * the file is damaged.
 */
internal fun decodeScaledJpeg(jpeg: ByteArray, maxEdge: Float, software: Boolean = false): Pair<Size, Bitmap> {
    var full = Size(0, 0)
    val scaled = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(jpeg))) { decoder, info, _ ->
        full = info.size
        if (software) decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val target = full.within(maxEdge)
        decoder.setTargetSize(target.width, target.height)
    }
    return full to scaled
}

/** This size, or the one it has once it is scaled down to [maxEdge] pixels on the long side. */
internal fun Size.within(maxEdge: Float): Size {
    val scale = minOf(1f, maxEdge / maxOf(width, height))
    return Size((width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1))
}
