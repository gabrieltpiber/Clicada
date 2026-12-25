package com.camapp.probe

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.camapp.probe.queue.CachedScan
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val CACHE_BYTES = 24 shl 20

/** The pictures for the strip and the roll. */
internal val thumbnails = ThumbnailCache { BitmapFactory.decodeFile(it.path)?.asImageBitmap() }

/**
 * Small pictures of finished scans. A file never changes, as each scan has files of its own. [decode]
 * reads one on a background thread.
 */
internal class ThumbnailCache(private val decode: (File) -> ImageBitmap?) {
    private val decoding = Dispatchers.IO.limitedParallelism(2)
    private val cache = object : LruCache<File, ImageBitmap>(CACHE_BYTES) {
        override fun sizeOf(key: File, value: ImageBitmap) = value.width * value.height * 4
    }

    /** Goes up with each [clear]. Like what is added to [cache], this changes only while that is locked. */
    private var generation = 0

    fun cached(file: File): ImageBitmap? = cache.get(file)

    /**
     * Reads [file] and keeps the picture, unless [clear] is called in the meantime. Null if it can't be
     * read: it may be damaged, too large for the memory that is left, or gone. Once a newer scan of the
     * same photo is ready, the files of the last one go away and the new one has other paths.
     */
    suspend fun load(file: File): ImageBitmap? = withContext(decoding) {
        val started = synchronized(cache) { generation }
        val picture = try {
            decode(file)
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
        if (picture != null) synchronized(cache) { if (generation == started) cache.put(file, picture) }
        picture
    }

    /** Frees the memory. What is being read right now won't be kept either. */
    fun clear() = synchronized(cache) {
        generation++
        cache.evictAll()
    }
}

/** Empty until there is a scan and it has been read. Whatever is around it has to say what it shows. */
@Composable
internal fun Thumbnail(scan: CachedScan?, modifier: Modifier) {
    val file = scan?.thumbnail
    var picture by remember(file) { mutableStateOf(file?.let { thumbnails.cached(it) }) }
    LaunchedEffect(file) {
        if (file != null && picture == null) picture = thumbnails.load(file)
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        picture?.let {
            Image(it, contentDescription = null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        }
    }
}
