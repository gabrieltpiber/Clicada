package com.camapp.probe

/**
 * Whose turn it is to have the camera. A session that is still finishing a photo keeps it, and the next one,
 * such as after a rotation, opens it only then. Otherwise it would take the camera away and the photo with it.
 *
 * Not thread-safe, so use it from the camera's own thread only.
 */
internal class CameraTurn {
    private var leaving = 0
    private var next: (() -> Unit)? = null

    /** Calls [open] once nobody is leaving any more. Another one that still waits is dropped, as it is outdated. */
    fun begin(open: () -> Unit) {
        if (leaving == 0) open() else next = open
    }

    /** Has a session [retire], which has to call what it is given once it is closed. Then comes [release]. */
    fun end(retire: (done: () -> Unit) -> Unit, release: () -> Unit) {
        leaving++
        retire {
            leaving--
            try {
                release()
            } finally {
                if (leaving == 0) next.also { next = null }?.invoke()
            }
        }
    }
}

/**
 * A camera that a session has asked for. Android can't be told to forget that. So the camera can still arrive
 * once nobody wants it any more, and would be taken away from whoever has opened one since. That is why a
 * session that has to go keeps its [CameraTurn] until this is settled.
 *
 * Not thread-safe either.
 */
internal class CameraOpening {
    private var underWay = false
    private var leave: (() -> Unit)? = null

    /** Call this right before asking for the camera, and [settle] once it is there, failed or takes too long. */
    fun begin() {
        underWay = true
    }

    /** Calls [leave] once no camera is on its way any more, which can be right now. */
    fun abandon(leave: () -> Unit) {
        if (underWay) this.leave = leave else leave()
    }

    /**
     * Returns whether the session goes on. If not, this has called [discard], for a camera that did arrive, and
     * then what [abandon] was given. Does nothing if there is nothing to settle.
     */
    fun settle(discard: () -> Unit = {}): Boolean {
        underWay = false
        val leave = leave ?: return true
        this.leave = null
        try {
            discard()
        } finally {
            leave()
        }
        return false
    }
}
