package com.zenmanage.kotlin.flags

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.zenmanage.kotlin.api.ApiClient
import com.zenmanage.kotlin.cache.Cache
import com.zenmanage.kotlin.config.Logger
import com.zenmanage.kotlin.config.NullLogger
import com.zenmanage.kotlin.context.Context
import com.zenmanage.kotlin.errors.FetchRulesException
import com.zenmanage.kotlin.rules.RuleEngine
import org.assertj.core.api.Assertions.assertThat
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

// What the tests of loading the rules share: an API, clocks and a cache that do as they are told.

internal const val KEY = "zenmanage_rules_v3"
internal const val DEFAULT = "default"

/** A rules file with one flag, "flag", that has this value. */
internal fun file(value: String, moreFields: String = ""): String =
    """{"version":"1","flags":[{"version":"1","type":"string","key":"flag","name":"flag",""" +
        """"target":{"value":{"value":{"string":"$value"}}},"rules":[]}]$moreFields}"""

/** The same, asked for at this time. */
internal fun fileAskedAt(value: String, millis: Long): String = file(value, ""","zenmanage_asked_at":${millis / 1000.0}""")

private val mapper = jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

internal fun rules(value: String): RulesResponse = mapper.readValue(file(value), RulesResponse::class.java)

internal fun flagsOf(value: String): List<Flag> = rules(value).flags!!.map(Flag::fromData)

/** What an evaluation of the flag serves. */
internal fun serve(manager: FlagManager): String = manager.single("flag", DEFAULT).asString()

internal fun copiesOf(manager: FlagManager): List<FlagManager> {
    val scoped = manager.withContext(Context.single("user", "u-1"))
    val defaults = DefaultsCollection().set("other", "x")
    return listOf(scoped, manager.withDefaults(defaults), scoped.withDefaults(defaults))
}

internal fun manager(
    api: ApiClient,
    cache: Cache,
    ttl: Int,
    logger: Logger,
    time: FakeTime,
    state: FlagManager.SharedState = FlagManager.SharedState(time.surroundings)
): FlagManager = FlagManager(api, cache, RuleEngine(), ttl, logger, state)

internal fun awaitLatch(latch: CountDownLatch) {
    assertThat(latch.await(10, TimeUnit.SECONDS)).describedAs("somebody opened the latch").isTrue()
}

/** Waits until a thread waits for something. */
internal fun awaitWaiting(thread: Thread) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (thread.state != Thread.State.WAITING) {
        assertThat(System.nanoTime()).describedAs("the thread is ${thread.state}").isLessThan(deadline)
        Thread.onSpinWait()
    }
}

/** Runs something on a thread of its own, and keeps what it returned or threw. */
internal class Call<T>(private val body: () -> T) {
    private var value: T? = null
    private var error: Throwable? = null
    private var interrupted = false

    val thread: Thread = Thread {
        try {
            value = body()
        } catch (throwable: Throwable) {
            error = throwable
        }
        interrupted = Thread.currentThread().isInterrupted
    }.apply {
        isDaemon = true
        start()
    }

    private fun join() {
        thread.join(10_000)
        assertThat(thread.isAlive).describedAs { "the call hangs at ${thread.stackTrace.toList()}" }.isFalse()
    }

    fun result(): T {
        join()
        error?.let { throw AssertionError("the call threw", it) }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    fun thrown(): Throwable? {
        join()
        return error
    }

    fun isInterrupted(): Boolean {
        join()
        return interrupted
    }

    companion object {
        fun serving(manager: FlagManager): Call<String> = Call { serve(manager) }

        fun refreshing(manager: FlagManager): Call<Unit> = Call { manager.refreshRules() }
    }
}

/** The time by both clocks, which only a test moves, and which thread is Android's main thread. */
internal class FakeTime {
    // Close to the end of the range, so that the tests cross the overflow of nanoTime().
    private val nanos = AtomicLong(Long.MAX_VALUE - TimeUnit.SECONDS.toNanos(5))
    private val millis = AtomicLong(Instant.parse("2026-12-28T12:00:00.123Z").toEpochMilli())

    @Volatile
    var mainThread: Thread? = null

    val surroundings = object : Surroundings() {
        override fun nanoTime(): Long = nanos.get()

        override fun wallTime(): Long = millis.get()

        override fun isMainThread(): Boolean = Thread.currentThread() === mainThread
    }
    val now: () -> Long = millis::get

    fun pass(duration: Duration) {
        nanos.addAndGet(duration.toNanos())
        millis.addAndGet(duration.toMillis())
    }

    fun seconds(seconds: Long) = pass(Duration.ofSeconds(seconds))

    /** Sets the clock, or lets a device sleep: only the wall clock moves. */
    fun moveWallClock(duration: Duration) {
        millis.addAndGet(duration.toMillis())
    }

    /** Runs something as if this were Android's main thread. */
    fun <T> onMainThread(body: () -> T): T {
        mainThread = Thread.currentThread()
        try {
            return body()
        } finally {
            mainThread = null
        }
    }
}

/** An API that serves "v1" for the first request, "v2" for the second and so on, unless told otherwise. */
internal class FakeApi : ApiClient("srv_test", "https://example.invalid", NullLogger(), false, "0", "test") {
    val requests = AtomicInteger()

    /** The threads that made the requests. */
    val threads = CopyOnWriteArrayList<Thread>()

    @Volatile
    var answer: (Int) -> RulesResponse = { rules("v$it") }

    override fun getRules(): RulesResponse {
        threads += Thread.currentThread()
        return answer(requests.incrementAndGet())
    }

    fun isDown() {
        answer = { throw FetchRulesException("the API is down ($it)", 503) }
    }

    fun isUp() {
        answer = { rules("v$it") }
    }

    /** Holds one request, by its number, until the test lets it go on. */
    fun holdRequest(held: Int): Gate {
        val gate = Gate()
        val answered = answer
        answer = {
            if (it == held) {
                gate.pass()
            }
            answered(it)
        }
        return gate
    }
}

/** Where a thread is held. An interrupt ends that as it ends a request of the ApiClient. */
internal class Gate {
    private val reached = CountDownLatch(1)
    private val open = CountDownLatch(1)

    fun pass() {
        reached.countDown()
        try {
            awaitLatch(open)
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
            throw FetchRulesException("Interrupted while fetching rules", exception)
        }
    }

    fun awaitReached() = awaitLatch(reached)

    fun open() = open.countDown()
}

/** Keeps the lifetime that set() gets, and what it was asked for. */
internal open class RecordingCache : Cache {
    val entries = ConcurrentHashMap<String, String>()
    val calls = CopyOnWriteArrayList<String>()

    override fun get(key: String): String? {
        calls += "get $key"
        return entries[key]
    }

    override fun set(key: String, value: String, ttlSeconds: Long) {
        calls += "set $key $ttlSeconds"
        entries[key] = value
    }

    override fun has(key: String): Boolean = entries.containsKey(key)

    override fun delete(key: String) {
        entries.remove(key)
    }

    override fun clear() = entries.clear()
}

/** Keeps what is logged at warning level or above. */
internal open class Recorder : Logger {
    val warnings = CopyOnWriteArrayList<String>()

    override fun debug(message: String) = Unit

    override fun info(message: String) = Unit

    override fun warn(message: String) {
        warnings += message
    }

    override fun error(message: String, throwable: Throwable) {
        warnings += message
    }
}
