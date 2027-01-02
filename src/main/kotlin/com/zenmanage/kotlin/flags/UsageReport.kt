package com.zenmanage.kotlin.flags

import java.util.concurrent.atomic.AtomicBoolean

/** The usage report of a flag from [FlagManager.all], sent once: when the flag's value is first read. */
internal class UsageReport(private val send: () -> Unit) {
    private val sent = AtomicBoolean()

    fun sendOnce() {
        if (sent.compareAndSet(false, true)) {
            send()
        }
    }
}
