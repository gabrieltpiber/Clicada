package com.camapp.probe.render

import java.util.concurrent.locks.ReentrantLock

/** How often a backend may bring the app down or fail in the middle of a photo before nobody tries it again. */
private const val STRIKES = 2

/** Vulkan stays the choice if OpenGL is faster by less than this, as it lets the screen go first more reliably. */
private const val CLEARLY_FASTER = .9

/**
 * Finds the fastest backend that develops [GrainTexture.Clouds] right on this phone. Each has to prove itself once
 * with a [probe], which takes a moment. After [keepIn], that lasts until the app or the phone's system is updated.
 *
 * [probe] tells how many microseconds a megapixel takes, 0 if the backend is of no use, or less if it is too busy to
 * tell. It can throw what its last argument does, and then the backend is still to be tried.
 */
internal class GrainBackends(
    private val probe: (GrainBackend, threads: Int, checkActive: () -> Unit) -> Long,
) {
    /** Held while the backends are tried. */
    private val trying = ReentrantLock()

    // All these are guarded by this object.
    private var store: BackendStore? = null
    private var known: BackendRecord? = null
    private val failed = mutableSetOf<GrainBackend>()

    /** The GPU that is at work for someone here. Only they may take its mark away again. */
    private var taken: GrainBackend? = null

    /** Remembers what was found in [store]. Does nothing if there is one already. */
    @Synchronized fun keepIn(store: BackendStore) {
        if (this.store != null) return
        this.store = store
        known = null
    }

    /**
     * Does [work] on the fastest backend, and returns what it returns. Tries whatever wasn't tried yet before, which
     * calls [checkActive] on this thread. The [work] gets the processor if another photo has a GPU or is trying one,
     * and also if storage fails, as nobody would know then that a GPU keeps bringing the app down.
     */
    fun <T> develop(threads: Int, checkActive: () -> Unit, work: (GrainBackend) -> T): T {
        val backend = fastest(threads, checkActive)
        if (backend == GrainBackend.Processor || !take(backend, durable = false)) return work(GrainBackend.Processor)
        try {
            return work(backend)
        } finally {
            release()
        }
    }

    /** What to develop on, once all have been tried that can be. Doesn't wait for anyone else who is at that. */
    private fun fastest(threads: Int, checkActive: () -> Unit): GrainBackend {
        if (trying.tryLock()) {
            try {
                for (backend in GrainBackend.entries) if (isNew(backend)) tryOut(backend, threads, checkActive)
            } finally {
                trying.unlock()
            }
        }
        return choice()
    }

    /**
     * Has nobody use [backend] again until the app restarts, as it failed in the middle of a photo. Whoever that was
     * calls this once the GPU has stopped, and can do so before [develop] returns.
     */
    @Synchronized fun gaveUp(backend: GrainBackend) {
        if (!failed.add(backend)) return
        // First, as one failure would cost two strikes if the app went down with both on record.
        if (taken == backend) store?.unmark()
        update { it.withStrike(backend) }
    }

    @Synchronized private fun choice(): GrainBackend {
        val paces = known().paces
        // Whether a GPU is worth it can't be told without the processor.
        val processor = paces[GrainBackend.Processor] ?: return GrainBackend.Processor
        val worthIt = paces.filter { (backend, pace) ->
            backend != GrainBackend.Processor && isAllowed(backend) && pace in 1..processor
        }
        return worthIt.minByOrNull { (backend, pace) ->
            if (backend == GrainBackend.Vulkan) pace * CLEARLY_FASTER else pace.toDouble()
        }?.key ?: GrainBackend.Processor
    }

    @Synchronized private fun isNew(backend: GrainBackend) = backend !in known().paces && isAllowed(backend)

    private fun isAllowed(backend: GrainBackend) = backend == GrainBackend.Processor ||
        backend !in failed && (known().strikes[backend] ?: 0) < STRIKES

    private fun tryOut(backend: GrainBackend, threads: Int, checkActive: () -> Unit) {
        val gpu = backend != GrainBackend.Processor
        if (gpu && !take(backend, durable = true)) return
        try {
            val pace = probe(backend, threads, checkActive)
            if (pace >= 0) update { it.copy(paces = it.paces + (backend to pace)) }
        } finally {
            if (gpu) release()
        }
    }

    /** Returns false if someone else has a GPU, or if it can't be noted that [backend] is at work. */
    @Synchronized private fun take(backend: GrainBackend, durable: Boolean): Boolean {
        known() // Takes in what the last process left behind, before this writes over it.
        if (taken != null || store?.mark(backend, durable) == false) return false
        taken = backend
        return true
    }

    @Synchronized private fun release() {
        taken = null
        store?.unmark()
    }

    private fun known(): BackendRecord = known ?: (store?.read() ?: BackendRecord()).also { known = it }

    /** What can't be kept has to be found out again after a restart. */
    @Synchronized private fun update(change: (BackendRecord) -> BackendRecord) {
        val next = change(known())
        known = next
        store?.write(next)
    }
}
