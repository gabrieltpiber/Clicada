package com.camapp.probe

/**
 * The JPEGs of the last scans of one photo that made way for others, so that going back to one takes no render.
 * There are never more than [maxScans], or more than [maxBytes] in all: the ones used longest ago go first. Previews
 * aren't kept, as each takes more memory than its JPEG and is quickly made again, see [decodeScan].
 *
 * Nothing here is synchronized.
 */
internal class RecentScans(private val maxScans: Int = 3, private val maxBytes: Long = 32L shl 20) {
    /** The one used longest ago comes first. */
    private val jpegs = LinkedHashMap<Recipe, ByteArray>(8, .75f, true)

    operator fun get(recipe: Recipe): ByteArray? = jpegs[recipe]

    /** Keeps the [jpeg] made with [recipe]. One that is too large by itself isn't worth all the others. */
    fun keep(recipe: Recipe, jpeg: ByteArray) {
        jpegs -= recipe
        if (jpeg.size > maxBytes) return
        jpegs[recipe] = jpeg
        while (jpegs.size > maxScans || jpegs.values.sumOf { it.size.toLong() } > maxBytes) {
            jpegs -= jpegs.keys.first()
        }
    }

    fun clear() = jpegs.clear()
}
