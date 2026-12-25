package com.camapp.probe

import androidx.compose.ui.graphics.ImageBitmap
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ThumbnailCacheTest {
    private val file = File("thumbnail.jpg")

    @Test fun keepsWhatItHasRead() = runBlocking {
        val picture = ImageBitmap(4, 3)
        val cache = ThumbnailCache { picture }
        assertNull(cache.cached(file))
        assertSame(picture, cache.load(file))
        assertSame(picture, cache.cached(file))
        cache.clear()
        assertNull(cache.cached(file))
    }

    @Test fun keepsNothingThatWasReadWhileItWasCleared() = runBlocking {
        val picture = ImageBitmap(4, 3)
        lateinit var cache: ThumbnailCache
        var cleared = false
        cache = ThumbnailCache {
            if (!cleared) cache.clear()
            cleared = true
            picture
        }
        assertSame(picture, cache.load(file)) // Still good for whoever asked.
        assertNull(cache.cached(file))
        cache.load(file)
        assertSame(picture, cache.cached(file))
    }

    @Test fun aPictureThatCannotBeReadIsLeftOut() = runBlocking {
        for (failure in listOf(OutOfMemoryError(), IOException(), IllegalArgumentException())) {
            val cache = ThumbnailCache { throw failure }
            assertNull(cache.load(file))
            assertNull(cache.cached(file))
        }
        assertNull(thumbnails.load(File("nowhere.jpg")))
    }
}
