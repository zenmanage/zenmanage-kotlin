package com.zenmanage.kotlin.flags

/** What loading the rules needs from the process it runs in. Tests replace it. */
internal open class Surroundings {
    /**
     * Only goes forward, and the difference between two values is time that has passed. On Android it stands still while
     * the device sleeps.
     */
    open fun nanoTime(): Long = System.nanoTime()

    /** The Unix time in milliseconds. It goes on while the device sleeps, but can be set to another time. */
    open fun wallTime(): Long = System.currentTimeMillis()

    /** Whether the calling thread is Android's main thread, which must not use the network or wait for it. */
    open fun isMainThread(): Boolean = Thread.currentThread() === androidMainThread
}

/** Looked up once. Null where there is no such thread, such as on a server. */
private val androidMainThread: Thread? = findMainThread("android.os.Looper")

/**
 * The thread of the main looper, through reflection because the class only exists on Android. In a unit test of an
 * Android app the class can be a stub, whose methods throw or return null.
 */
internal fun findMainThread(looperClass: String): Thread? =
    try {
        val type = Class.forName(looperClass)
        type.getMethod("getMainLooper").invoke(null)?.let { type.getMethod("getThread").invoke(it) as? Thread }
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: LinkageError) {
        null
    }
