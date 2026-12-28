package com.zenmanage.kotlin.flags

import com.zenmanage.kotlin.errors.FetchRulesException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.CopyOnWriteArrayList

/** Android's main thread never makes a request, uses the cache or waits. The test's thread plays its part here. */
class FlagManagerMainThreadTest {
    private val api = FakeApi()
    private val time = FakeTime()
    private val logger = Recorder()
    private val cacheThreads = CopyOnWriteArrayList<Thread>()
    private val cache = object : RecordingCache() {
        override fun get(key: String): String? {
            cacheThreads += Thread.currentThread()
            return super.get(key)
        }

        override fun set(key: String, value: String, ttlSeconds: Long) {
            cacheThreads += Thread.currentThread()
            super.set(key, value, ttlSeconds)
        }
    }
    private val manager = manager(api, cache, TTL, logger, time)

    /** Waits for the load in the background, as an evaluation on another thread does when there are no rules. */
    private fun awaitBackgroundLoad() {
        api.threads.forEach { it.join(10_000) }
    }

    private fun assertMainThreadStayedFree() {
        assertThat(api.threads).isNotEmpty().doesNotContain(Thread.currentThread())
        assertThat(cacheThreads).isNotEmpty().doesNotContain(Thread.currentThread())
        assertThat(api.threads).allMatch { it.isDaemon }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun withoutRulesItServesTheDefaultAndOneLoadRunsInTheBackground(works: Boolean) {
        if (!works) {
            api.isDown()
        }
        val gate = api.holdRequest(1)

        time.onMainThread {
            repeat(3) { assertThat(serve(manager)).isEqualTo(DEFAULT) }
            assertThat(manager.withDefaults(DefaultsCollection().set("mine", 1)).all().map { it.key }).containsExactly("mine")
            gate.awaitReached()
            assertThat(copiesOf(manager).map(::serve)).containsOnly(DEFAULT)
        }

        // Another thread waits for that load and shares it.
        val other = Call.serving(manager)
        awaitWaiting(other.thread)
        gate.open()
        val expected = if (works) "v1" else DEFAULT
        assertThat(other.result()).isEqualTo(expected)
        awaitBackgroundLoad()
        assertThat(time.onMainThread { serve(manager) }).isEqualTo(expected)
        assertThat(api.requests).hasValue(1)
        assertThat(logger.warnings).hasSize(if (works) 0 else 1)
        assertMainThreadStayedFree()
    }

    @Test
    fun afterTheTtlItServesTheOldRulesWhileTheBackgroundLoads() {
        Call.serving(manager).result()
        time.seconds(TTL + 1L)
        val gate = api.holdRequest(2)

        time.onMainThread {
            assertThat(serve(manager)).isEqualTo("v1")
            gate.awaitReached()
            assertThat(serve(manager)).isEqualTo("v1")
        }
        gate.open()
        awaitBackgroundLoad()
        assertThat(time.onMainThread { serve(manager) }).isEqualTo("v2")
        assertThat(api.requests).hasValue(2)
        assertMainThreadStayedFree()
    }

    @Test
    fun itDoesNotWaitForALoadOfAnotherThread() {
        val gate = api.holdRequest(1)
        val load = Call.serving(manager)
        gate.awaitReached()

        assertThat(time.onMainThread { serve(manager) }).isEqualTo(DEFAULT)
        gate.open()
        assertThat(load.result()).isEqualTo("v1")
        assertThat(api.requests).hasValue(1)
    }

    @Test
    fun refreshThrowsAndIsNotAFailedLoad() {
        time.onMainThread {
            assertThat(assertThrows<FetchRulesException> { manager.refreshRules() }).hasMessageContaining("main thread")
        }

        assertThat(api.requests).hasValue(0)
        assertThat(cache.calls).isEmpty()
        assertThat(logger.warnings).isEmpty()
        assertThat(serve(manager)).isEqualTo("v1")
        manager.refreshRules()
        assertThat(serve(manager)).isEqualTo("v2")
    }

    @Test
    fun anErrorInTheBackgroundIsLoggedAndTheNextCallLoads() {
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
        try {
            api.answer = { throw NoClassDefFoundError("a test") }
            time.onMainThread { serve(manager) }
            while (api.threads.isEmpty()) {
                Thread.onSpinWait()
            }
            awaitBackgroundLoad()
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }

        assertThat(uncaught).isEmpty()
        assertThat(logger.warnings).containsExactly("Failed to load rules in the background: a test")
        api.isUp()
        assertThat(serve(manager)).isEqualTo("v2")
    }

    @Test
    fun theMainThreadIsLookedUpSafely() {
        assertThat(findMainThread(FakeLooper::class.java.name)).isSameAs(FakeLooper.owner)
        // A server has no such class. The Android jar of a unit test has methods that throw, or return null.
        assertThat(findMainThread("android.os.NoLooper")).isNull()
        assertThat(findMainThread("android.os.Looper")).isNull()
        assertThat(findMainThread(EmptyLooper::class.java.name)).isNull()
        assertThat(Surroundings().isMainThread()).isFalse()
    }

    class FakeLooper {
        @Suppress("unused")
        fun getThread(): Thread = owner

        companion object {
            val owner = Thread()

            @JvmStatic
            fun getMainLooper(): FakeLooper = FakeLooper()
        }
    }

    object EmptyLooper {
        @JvmStatic
        fun getMainLooper(): EmptyLooper? = null
    }

    private companion object {
        const val TTL = 60
    }
}
