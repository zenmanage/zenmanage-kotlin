package com.zenmanage.kotlin.config

/** Logs, without letting a logger that throws get in the way of what the SDK is doing. */
internal inline fun Logger.safely(log: Logger.() -> Unit) {
    try {
        log()
    } catch (_: Exception) {
        // Nowhere left to report it.
    }
}
