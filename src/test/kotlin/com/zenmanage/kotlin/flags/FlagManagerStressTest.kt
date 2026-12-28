package com.zenmanage.kotlin.flags

import com.zenmanage.kotlin.cache.InMemoryCache
import com.zenmanage.kotlin.config.NullLogger
import com.zenmanage.kotlin.errors.FetchRulesException
import com.zenmanage.kotlin.rules.RuleEngine
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/** Many threads evaluate, refresh and are interrupted at random, while the API fails at random. */
class FlagManagerStressTest {
    private val problems = ConcurrentLinkedQueue<String>()
    private val loading = AtomicInteger()

    @Volatile
    private var loader: Thread? = null

    /** The newest version that some evaluation has served. */
    private val served = AtomicInteger()
    private val refreshed = AtomicInteger()
    private val failed = AtomicInteger()
    private val interrupted = AtomicInteger()
    private val inBackground = AtomicInteger()
    private val stop = AtomicBoolean()

    /** Every other thread is one that must not wait or load, as if Android had several main threads. */
    private val isMain: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }

    private fun random(bound: Int) = ThreadLocalRandom.current().nextInt(bound)

    private fun answer(number: Int): RulesResponse {
        if (loading.incrementAndGet() > 1) {
            problems += "two loads at a time"
        }
        if (isMain.get()) {
            problems += "a load on the main thread"
        }
        if (Thread.currentThread().isDaemon && Thread.currentThread().name == "zenmanage-rules") {
            inBackground.incrementAndGet()
        }
        loader = Thread.currentThread()
        try {
            Thread.sleep(0, random(500_000))
            if (random(3) == 0) {
                throw FetchRulesException("the API is down", 503)
            }
            if (random(50) == 0) {
                throw StackOverflowError("a test")
            }
            return rules(number.toString())
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
            interrupted.incrementAndGet()
            throw FetchRulesException("Interrupted while fetching rules", exception)
        } finally {
            loader = null
            loading.decrementAndGet()
        }
    }

    @Test
    fun loadsTakeTurnsAndRulesNeverGoBack() {
        val api = FakeApi().apply { answer = ::answer }
        val start = System.nanoTime()
        val startMillis = System.currentTimeMillis()
        val wall = AtomicLong(startMillis)
        // The time runs a thousand times as fast, so the TTL and the wait of two seconds take two milliseconds.
        val surroundings = object : Surroundings() {
            override fun nanoTime(): Long = start + (System.nanoTime() - start) * 1000

            // Never the same twice, so that a request is never as old as the one before it.
            override fun wallTime(): Long =
                wall.updateAndGet { maxOf(it + 1, startMillis + TimeUnit.NANOSECONDS.toMillis(nanoTime() - start)) }

            override fun isMainThread(): Boolean = isMain.get()
        }
        val manager = FlagManager(api, InMemoryCache(), RuleEngine(), 2, NullLogger(), FlagManager.SharedState(surroundings))

        val threads = List(THREADS) { index ->
            Thread {
                isMain.set(index % 2 == 0)
                work(manager, api)
            }.apply {
                isDaemon = true
                start()
            }
        }
        // Longer on a machine that is too busy to do much in that time.
        while (System.nanoTime() - start < DURATION || (System.nanoTime() - start < 3 * DURATION && !hasDoneEnough())) {
            Thread.sleep(1)
            (if (random(2) == 0) loader else threads[random(THREADS)])?.interrupt()
        }
        stop.set(true)
        threads.forEach { thread ->
            thread.join(5000)
            assertThat(thread.isAlive).describedAs { "a thread hangs at ${thread.stackTrace.toList()}" }.isFalse()
        }

        assertThat(problems.distinct()).isEmpty()
        assertThat(hasDoneEnough()).describedAs("enough happened: ${counts()}").isTrue()
    }

    /**
     * An app starts over and over with the rules that it saved before, and all its threads evaluate at once. None may get
     * a default, and no load may lose its rules to older ones that the main thread found in the cache.
     */
    @Test
    fun anAppThatStartsNeverServesDefaultsOverSavedRules() {
        val time = FakeTime()
        val cache = InMemoryCache(time.now)
        val api = FakeApi().apply { answer = ::answer }
        cache.set(KEY, fileAskedAt("0", time.now()), 60)
        val pool = Executors.newFixedThreadPool(STARTING_THREADS) { Thread(it).apply { isDaemon = true } }
        val starts = AtomicInteger()
        val fromSaved = AtomicInteger()
        val deadline = System.nanoTime() + DURATION
        while (System.nanoTime() < deadline) {
            // Within the TTL, past it, or neither, since the clock also moves while they evaluate.
            time.seconds(random(4).toLong())
            val surroundings = object : Surroundings() {
                override fun nanoTime(): Long = time.surroundings.nanoTime()

                override fun wallTime(): Long = time.surroundings.wallTime()

                override fun isMainThread(): Boolean = isMain.get()
            }
            val state = FlagManager.SharedState(surroundings)
            val manager = FlagManager(api, cache, RuleEngine(), 2, NullLogger(), state)
            val newest = AtomicInteger()
            val atOnce = CyclicBarrier(STARTING_THREADS)
            val before = served.get()
            List(STARTING_THREADS) { index ->
                pool.submit {
                    isMain.set(index == 0)
                    atOnce.await(10, TimeUnit.SECONDS)
                    LockSupport.parkNanos(random(300_000).toLong())
                    repeat(5) { round ->
                        if (index == 1 && round == 2 && random(4) == 0) {
                            runCatching { manager.refreshRules() }
                        }
                        if (index == 2) {
                            time.pass(Duration.ofMillis(random(700).toLong()))
                        }
                        evaluateAtStart(manager, newest, before, fromSaved)
                    }
                }
            }.forEach { it.get(20, TimeUnit.SECONDS) }
            // A load in the background can go on after the last evaluation, and may not mix with the next start.
            awaitLoad(state)
            starts.incrementAndGet()
        }
        pool.shutdown()

        assertThat(problems.distinct()).isEmpty()
        assertThat(listOf(starts, fromSaved, inBackground).map { it.get() })
            .describedAs("starts, main thread reads that got saved rules, background loads").allMatch { it >= 10 }
    }

    private fun evaluateAtStart(manager: FlagManager, newest: AtomicInteger, before: Int, fromSaved: AtomicInteger) {
        val floor = newest.get()
        runCatching { manager.single("flag", "-1").asString().toInt() }
            .onSuccess { version ->
                if (version < 0) {
                    problems += "a default in place of saved rules, on the main thread: ${isMain.get()}"
                } else if (version < floor) {
                    problems += "rules went back"
                }
                if (isMain.get() && version in 0..before) {
                    fromSaved.incrementAndGet()
                }
                newest.accumulateAndGet(version, ::maxOf)
                served.accumulateAndGet(version, ::maxOf)
            }
            .onFailure { if (it !is StackOverflowError) problems += it.toString() }
    }

    private fun counts() = listOf(refreshed, failed, interrupted, inBackground).map { it.get() }

    private fun hasDoneEnough() = counts().all { it >= 10 }

    private fun work(manager: FlagManager, api: FakeApi) {
        while (!stop.get()) {
            runCatching {
                if (!isMain.get() && random(500) == 0) refresh(manager, api) else evaluate(manager)
            }.onFailure { error ->
                if (error is StackOverflowError) failed.incrementAndGet() else problems += error.toString()
            }
            if (random(4) == 0) {
                Thread.interrupted()
            }
            if (random(10) == 0) {
                LockSupport.parkNanos(10_000)
            }
        }
    }

    private fun evaluate(manager: FlagManager) {
        val before = served.get()
        val version = manager.single("flag", "0").asString().toInt()
        if (version < before) {
            problems += "rules went back"
        }
        served.accumulateAndGet(version, ::maxOf)
    }

    private fun refresh(manager: FlagManager, api: FakeApi) {
        val before = api.requests.get()
        try {
            manager.refreshRules()
        } catch (_: FetchRulesException) {
            failed.incrementAndGet()
            return
        }
        refreshed.incrementAndGet()
        val version = manager.single("flag", "0").asString().toInt()
        if (version <= before) {
            problems += "a refresh succeeded with rules from before it"
        }
        served.accumulateAndGet(version, ::maxOf)
    }

    private companion object {
        const val THREADS = 24
        const val STARTING_THREADS = 6
        val DURATION: Long = TimeUnit.SECONDS.toNanos(3)
    }
}
