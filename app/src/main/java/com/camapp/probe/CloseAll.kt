package com.camapp.probe

/**
 * Runs every one of [steps] in order, whatever the others throw. An exception goes to [onFailure]. An
 * [Error] is thrown again once all steps are done, with any later ones attached to the first.
 */
internal fun closeAll(vararg steps: () -> Unit, onFailure: (Exception) -> Unit) {
    var fatal: Throwable? = null
    for (step in steps) {
        try {
            step()
        } catch (e: Exception) {
            onFailure(e)
        } catch (e: Throwable) {
            val first = fatal
            if (first == null) fatal = e else first.addSuppressed(e) // Kotlin's, which skips [first] itself.
        }
    }
    fatal?.let { throw it }
}
