package com.zenmanage.kotlin.flags

import com.zenmanage.kotlin.cache.Cache
import com.zenmanage.kotlin.errors.FetchRulesException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Android's main thread never makes a request, waits or writes the cache. It only reads the cache, when there are no rules
 * in memory. The test's thread plays its part here.
 */
class FlagManagerMainThreadTest {
    private val api = FakeApi()
    private val time = FakeTime()
    private val logger = Recorder()
    private val mainThreadReads = AtomicInteger()

    /** Runs once, after the main thread has read the entry and before it gets it. */
    private var whileMainThreadReads: () -> Unit = {}
    private val cache = object : RecordingCache() {
        override fun get(key: String): String? {
            val entry = super.get(key)
            if (time.surroundings.isMainThread()) {
                mainThreadReads.incrementAndGet()
                val action = whileMainThreadReads
                whileMainThreadReads = {}
                action()
            }
            return entry
        }

        override fun set(key: String, value: String, ttlSeconds: Long) {
            assertThat(time.surroundings.isMainThread()).describedAs("the main thread writes the cache").isFalse()
            super.set(key, value, ttlSeconds)
        }
    }
    private val state = FlagManager.SharedState(time.surroundings)
    private val manager = manager(api, cache, TTL, logger, time, state)

    private fun awaitRequests(count: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (api.threads.size < count) {
            assertThat(System.nanoTime()).describedAs("request $count is made").isLessThan(deadline)
            Thread.onSpinWait()
        }
    }

    /** Waits for the load in the background, as an evaluation on another thread does when there are no rules. */
    private fun awaitBackgroundLoad() {
        api.threads.forEach { it.join(10_000) }
    }

    private fun serveOnMain(from: FlagManager = manager): String = time.onMainThread { serve(from) }

    /** Rules that an app which ran before has saved, this many seconds ago. */
    private fun saveRules(value: String, secondsAgo: Long) {
        cache.entries[KEY] = fileAskedAt(value, time.now() - secondsAgo * 1000)
    }

    private fun assertMainThreadStayedFree() {
        assertThat(api.threads).isNotEmpty().doesNotContain(Thread.currentThread())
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

    // An app that starts, with rules that it saved before.

    @Test
    fun savedRulesWithinTheirTtlAreUsedForTheRestOfItWithoutALoad() {
        saveRules("saved", secondsAgo = 50)

        repeat(3) { assertThat(serveOnMain()).isEqualTo("saved") }
        awaitLoad(state)
        assertThat(cache.calls).describedAs("no other thread reads it again").containsExactly("get $KEY")
        assertThat(copiesOf(manager).map(::serve)).containsOnly("saved")
        time.seconds(9)
        assertThat(serveOnMain()).isEqualTo("saved")
        assertThat(api.requests).hasValue(0)
        assertThat(mainThreadReads).hasValue(1)

        time.seconds(2)
        val gate = api.holdRequest(1)
        assertThat(serveOnMain()).isEqualTo("saved")
        gate.awaitReached()
        gate.open()
        awaitBackgroundLoad()
        assertThat(serveOnMain()).isEqualTo("v1")
        assertThat(mainThreadReads).hasValue(1)
        assertMainThreadStayedFree()
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun savedRulesPastTheirTtlAreServedWhileTheBackgroundLoads(works: Boolean) {
        saveRules("saved", secondsAgo = TTL + 1L)
        if (!works) {
            api.isDown()
        }
        val gate = api.holdRequest(1)

        assertThat(serveOnMain()).isEqualTo("saved")
        gate.awaitReached()
        assertThat(serveOnMain()).isEqualTo("saved")
        gate.open()
        awaitBackgroundLoad()

        assertThat(serveOnMain()).isEqualTo(if (works) "v1" else "saved")
        assertThat(api.requests).hasValue(1)
        assertThat(mainThreadReads).hasValue(1)
        assertThat(logger.warnings)
            .isEqualTo(if (works) emptyList() else listOf("Failed to load rules, keeping the old rules: the API is down (1)"))
        assertMainThreadStayedFree()
    }

    @Test
    fun anEntryWithoutATimeCountsAsNew() {
        cache.entries[KEY] = file("theirs")

        assertThat(serveOnMain()).isEqualTo("theirs")
        time.seconds(TTL - 1L)
        assertThat(serveOnMain()).isEqualTo("theirs")
        assertThat(api.requests).hasValue(0)
    }

    @Test
    fun withoutATtlSavedRulesOnlyServeUntilTheLoadIsDone() {
        saveRules("saved", secondsAgo = 1)
        val forever = manager(api, cache, 0, logger, time)

        val gate = api.holdRequest(1)
        assertThat(serveOnMain(forever)).isEqualTo("saved")
        gate.awaitReached()
        gate.open()
        awaitBackgroundLoad()
        assertThat(serveOnMain(forever)).isEqualTo("v1")
    }

    @ParameterizedTest
    @ValueSource(strings = ["missing", "unreadable", "throws"])
    fun withoutUsableSavedRulesItServesTheDefaultAndReadsTheCacheOnceForEachLoad(entry: String) {
        if (entry == "unreadable") {
            cache.entries[KEY] = "half a fi"
        }
        api.isDown()
        val gate = api.holdRequest(1)
        val failing = object : Cache by cache {
            override fun get(key: String): String? {
                val value = cache.get(key)
                return if (entry == "throws") throw IllegalStateException("no disk") else value
            }
        }
        val manager = manager(api, failing, TTL, logger, time)

        repeat(3) { assertThat(serveOnMain(manager)).isEqualTo(DEFAULT) }
        gate.awaitReached()
        repeat(3) { assertThat(serveOnMain(manager)).isEqualTo(DEFAULT) }
        gate.open()
        awaitBackgroundLoad()
        repeat(3) { assertThat(serveOnMain(manager)).isEqualTo(DEFAULT) }
        assertThat(mainThreadReads).hasValue(1)
        assertThat(api.requests).hasValue(1)
        // One about the cache, if it is broken, and one about the load.
        assertThat(logger.warnings).hasSize(if (entry == "missing") 1 else 2).allMatch { "rules" in it }

        time.seconds(31)
        repeat(3) { assertThat(serveOnMain(manager)).isEqualTo(DEFAULT) }
        awaitRequests(2)
        assertThat(mainThreadReads).hasValue(2)
    }

    @ParameterizedTest
    @CsvSource("1, true", "61, true", "1, false", "61, false")
    fun savedRulesFoundDuringALoadOfAnotherThreadServeUntilItEnds(secondsAgo: Long, works: Boolean) {
        if (!works) {
            api.isDown()
        }
        val gate = api.holdRequest(1)
        val load = Call.serving(manager)
        gate.awaitReached()
        saveRules("saved", secondsAgo)

        repeat(3) { assertThat(serveOnMain()).isEqualTo("saved") }
        assertThat(mainThreadReads).hasValue(1)
        gate.open()

        val expected = if (works) "v1" else "saved"
        assertThat(load.result()).isEqualTo(expected)
        assertThat(serveOnMain()).isEqualTo(expected)
        assertThat(logger.warnings)
            .isEqualTo(if (works) emptyList() else listOf("Failed to load rules, keeping the old rules: the API is down (1)"))

        // The load has started the TTL, or the wait.
        time.seconds(if (works) TTL - 1L else 29)
        assertThat(serve(manager)).isEqualTo(expected)
        assertThat(api.requests).hasValue(1)
        time.seconds(2)
        serve(manager)
        assertThat(api.requests).hasValue(2)
    }

    /** A load reads the cache first. If the main thread has the rules in memory by then, there is nothing left to load. */
    @Test
    fun aLoadThatBeginsWhileTheMainThreadReadsMakesNoRequest() {
        saveRules("saved", secondsAgo = 1)
        lateinit var other: Call<String>
        whileMainThreadReads = {
            other = Call.serving(manager)
            awaitWaiting(other.thread)
        }

        assertThat(serveOnMain()).isEqualTo("saved")
        assertThat(other.result()).isEqualTo("saved")
        assertThat(api.requests).hasValue(0)
    }

    @Test
    fun aLoadThatFindsTheRulesOfTheMainThreadInMemoryMakesNoRequest() {
        saveRules("saved", secondsAgo = 1)
        val reading = Gate()
        val slow = object : Cache by cache {
            override fun get(key: String): String? {
                if (!time.surroundings.isMainThread()) {
                    reading.pass()
                }
                return cache.get(key)
            }
        }
        val manager = manager(api, slow, TTL, logger, time)
        val load = Call.serving(manager)
        reading.awaitReached()

        assertThat(serveOnMain(manager)).isEqualTo("saved")
        reading.open()
        assertThat(load.result()).isEqualTo("saved")
        assertThat(api.requests).hasValue(0)
    }

    @Test
    fun aSlowReadDoesNotPutOlderRulesBack() {
        saveRules("saved", secondsAgo = 1)
        val gate = api.holdRequest(1)
        val load = Call.refreshing(manager)
        gate.awaitReached()
        whileMainThreadReads = {
            gate.open()
            load.result()
        }

        assertThat(serveOnMain()).isEqualTo("v1")
        assertThat(mainThreadReads).hasValue(1)
        time.seconds(TTL - 1L)
        assertThat(serve(manager)).isEqualTo("v1")
    }

    /** Another process refreshed after the load that is running made its request. */
    @Test
    fun aRunningLoadDoesNotReplaceNewerSavedRules() {
        val gate = api.holdRequest(1)
        val load = Call.serving(manager)
        gate.awaitReached()
        time.seconds(5)
        saveRules("theirs", secondsAgo = 0)

        assertThat(serveOnMain()).isEqualTo("theirs")
        gate.open()
        assertThat(load.result()).isEqualTo("theirs")
        assertThat(serveOnMain()).isEqualTo("theirs")
        assertThat(cache.entries[KEY]).contains("theirs")
    }

    /** The load reads the cache a second time when it has its answer. The main thread finds saved rules during that. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun savedRulesFoundWhileTheLoadEndsAreNotLost(works: Boolean) {
        if (!works) {
            api.isDown()
        }
        val secondRead = Gate()
        val readsOfTheLoad = AtomicInteger()
        val slow = object : Cache by cache {
            override fun get(key: String): String? {
                val entry = cache.get(key)
                if (!time.surroundings.isMainThread() && readsOfTheLoad.incrementAndGet() == 2) {
                    secondRead.pass()
                }
                return entry
            }
        }
        val manager = manager(api, slow, TTL, logger, time)
        val request = api.holdRequest(1)
        val load = Call.serving(manager)
        request.awaitReached()

        if (works) {
            // Newer than the answer, which must not be served for a moment either.
            time.seconds(5)
            saveRules("theirs", secondsAgo = 0)
            assertThat(serveOnMain(manager)).isEqualTo("theirs")
            request.open()
            secondRead.awaitReached()
        } else {
            request.open()
            secondRead.awaitReached()
            saveRules("theirs", secondsAgo = 1)
            assertThat(serveOnMain(manager)).isEqualTo("theirs")
        }
        assertThat(serveOnMain(manager)).isEqualTo("theirs")
        secondRead.open()
        assertThat(load.result()).isEqualTo("theirs")
        assertThat(serveOnMain(manager)).isEqualTo("theirs")
        assertThat(api.requests).hasValue(1)
        if (!works) {
            assertThat(logger.warnings).containsExactly("Failed to load rules, keeping the old rules: the API is down (1)")
            time.seconds(29)
            assertThat(serve(manager)).isEqualTo("theirs")
            assertThat(api.requests).hasValue(1)
            time.seconds(2)
            serve(manager)
            assertThat(api.requests).hasValue(2)
        }
    }

    @ParameterizedTest
    @ValueSource(longs = [1, 61])
    fun savedRulesFoundDuringTheWaitNeitherEndNorRestartIt(secondsAgo: Long) {
        api.isDown()
        assertThat(serve(manager)).isEqualTo(DEFAULT)
        time.seconds(20)
        saveRules("saved", secondsAgo)

        assertThat(serveOnMain()).isEqualTo("saved")
        time.seconds(9)
        assertThat(serve(manager)).isEqualTo("saved")
        assertThat(api.requests).hasValue(1)
        time.seconds(2)
        assertThat(serve(manager)).isEqualTo("saved")
        assertThat(api.requests).hasValue(2)
        assertThat(mainThreadReads).hasValue(1)
    }

    @Test
    fun aLoadThatFailsWhileTheMainThreadReadsStillStartsItsWait() {
        api.isDown()
        val gate = api.holdRequest(1)
        val load = Call.serving(manager)
        gate.awaitReached()
        saveRules("saved", secondsAgo = 1)
        whileMainThreadReads = {
            // So that the load finds nothing itself.
            cache.entries.clear()
            gate.open()
            load.result()
        }

        assertThat(serveOnMain()).isEqualTo("saved")
        time.seconds(29)
        assertThat(serve(manager)).isEqualTo("saved")
        assertThat(api.requests).hasValue(1)
        time.seconds(2)
        serve(manager)
        assertThat(api.requests).hasValue(2)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun flagsThatTheAppSetsMeanwhileWin(duringALoad: Boolean) {
        saveRules("saved", secondsAgo = 1)
        val gate = api.holdRequest(1)
        val load = if (duringALoad) Call.refreshing(manager) else null
        if (load != null) {
            gate.awaitReached()
        }
        whileMainThreadReads = { state.flags = flagsOf("mine") }

        assertThat(serveOnMain()).isEqualTo("mine")
        gate.open()
        load?.result()
        time.seconds(TTL - 1L)
        assertThat(serveOnMain()).isEqualTo("mine")
        assertThat(mainThreadReads).hasValue(1)
    }

    /** They are the best there is, but a refresh was to replace them, so the next load asks the API. */
    @Test
    fun afterAFailedRefreshSavedRulesAreServedAndTheNextLoadAsksTheApi() {
        api.isDown()
        assertThrows<FetchRulesException> { manager.refreshRules() }
        saveRules("saved", secondsAgo = 1)

        assertThat(serveOnMain()).isEqualTo("saved")
        time.seconds(29)
        assertThat(serve(manager)).isEqualTo("saved")
        assertThat(api.requests).hasValue(1)
        api.isUp()
        time.seconds(2)
        assertThat(serve(manager)).isEqualTo("v2")
    }

    @Test
    fun afterAFailedRefreshAndItsWaitSavedRulesDoNotHoldUpTheLoad() {
        api.isDown()
        assertThrows<FetchRulesException> { manager.refreshRules() }
        time.seconds(31)
        saveRules("saved", secondsAgo = 1)
        api.isUp()
        val gate = api.holdRequest(2)

        assertThat(serveOnMain()).isEqualTo("saved")
        gate.awaitReached()
        gate.open()
        awaitBackgroundLoad()
        assertThat(serveOnMain()).isEqualTo("v2")
    }

    @Test
    fun aCacheThatEvaluatesDuringTheReadGetsTheDefault() {
        saveRules("saved", secondsAgo = 1)
        var inner: String? = null
        whileMainThreadReads = {
            inner = serve(manager)
            assertThrows<FetchRulesException> { manager.refreshRules() }
        }

        assertThat(serveOnMain()).isEqualTo("saved")
        assertThat(inner).isEqualTo(DEFAULT)
    }

    @Test
    fun anErrorDuringTheReadDoesNotKeepOthersFromLoading() {
        whileMainThreadReads = { throw NoClassDefFoundError("a test") }

        assertThrows<NoClassDefFoundError> { serveOnMain() }
        assertThat(serve(manager)).isEqualTo("v1")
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
            awaitRequests(1)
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
