package com.zenmanage.kotlin.flags

import com.zenmanage.kotlin.errors.FetchRulesException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** Threads that share a load, and what an interrupt, an error or a call from inside a load does to it. */
class FlagManagerThreadsTest {
    private val api = FakeApi()
    private val time = FakeTime()
    private val logger = Recorder()
    private val cache = RecordingCache()
    private val manager = manager(api, cache, TTL, logger, time)

    private fun waitingEvaluations(count: Int): List<Call<String>> {
        val copies = copiesOf(manager)
        return List(count) { index -> Call.serving(copies[index % copies.size]).also { awaitWaiting(it.thread) } }
    }

    private fun assertResults(expected: String, calls: List<Call<String>>) {
        assertThat(calls.map { it.result() }).containsOnly(expected)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun evaluationsShareTheFirstLoad(works: Boolean) {
        if (!works) {
            api.isDown()
        }
        val gate = api.holdRequest(1)
        val first = Call.serving(manager)
        gate.awaitReached()
        val others = waitingEvaluations(11)
        gate.open()

        assertResults(if (works) "v1" else DEFAULT, others + first)
        assertThat(api.requests).hasValue(1)
        assertThat(logger.warnings).hasSize(if (works) 0 else 1)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun duringAReloadOtherEvaluationsGetTheOldRulesAtOnce(works: Boolean) {
        serve(manager)
        time.seconds(TTL + 1L)
        if (!works) {
            api.isDown()
        }
        val gate = api.holdRequest(2)
        val reload = Call.serving(manager)
        gate.awaitReached()

        assertResults("v1", List(12) { Call.serving(copiesOf(manager)[it % 3]) })
        gate.open()
        assertThat(reload.result()).isEqualTo(if (works) "v2" else "v1")
        assertThat(api.requests).hasValue(2)
        assertThat(logger.warnings).hasSize(if (works) 0 else 1)
    }

    @Test
    fun evaluationsDoNotWaitUntilTheRulesAreSaved() {
        val saving = Gate()
        val slow = object : RecordingCache() {
            override fun set(key: String, value: String, ttlSeconds: Long) = saving.pass()
        }
        val slowly = manager(api, slow, TTL, logger, time)
        val request = api.holdRequest(1)
        val first = Call.serving(slowly)
        request.awaitReached()
        val waiting = Call.serving(slowly)
        awaitWaiting(waiting.thread)
        request.open()
        saving.awaitReached()

        assertThat(waiting.result()).isEqualTo("v1")
        assertThat(Call.serving(slowly).result()).isEqualTo("v1")
        saving.open()
        assertThat(first.result()).isEqualTo("v1")
        assertThat(api.requests).hasValue(1)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun aRefreshDuringTheFirstLoadMakesItsOwnRequest(works: Boolean) {
        if (!works) {
            api.isDown()
        }
        val first = api.holdRequest(1)
        val second = api.holdRequest(2)
        val load = Call.serving(manager)
        first.awaitReached()
        val refresh = Call.refreshing(manager)
        awaitWaiting(refresh.thread)
        val evaluations = waitingEvaluations(3)
        assertThat(api.requests).hasValue(1)

        first.open()
        second.awaitReached()
        // The refresh has its request now, and nobody else waits for that.
        assertResults(if (works) "v1" else DEFAULT, evaluations + load)
        second.open()
        if (works) {
            assertThat(refresh.thrown()).isNull()
        } else {
            assertThat(refresh.thrown()).hasMessage("the API is down (2)")
        }
        assertThat(serve(manager)).isEqualTo(if (works) "v2" else DEFAULT)
    }

    @Test
    fun aRefreshDuringAReloadMakesItsOwnRequest() {
        serve(manager)
        time.seconds(TTL + 1L)
        val gate = api.holdRequest(2)
        val reload = Call.serving(manager)
        gate.awaitReached()
        val refresh = Call.refreshing(copiesOf(manager)[0])
        awaitWaiting(refresh.thread)
        assertThat(serve(manager)).isEqualTo("v1")

        gate.open()
        assertThat(refresh.thrown()).isNull()
        assertThat(reload.result()).isIn("v2", "v3")
        assertThat(serve(manager)).isEqualTo("v3")
        assertThat(api.requests).hasValue(3)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun refreshesThatWaitForAnotherShareTheNextRequest(works: Boolean) {
        if (!works) {
            api.isDown()
        }
        val first = api.holdRequest(1)
        val second = api.holdRequest(2)
        val running = Call.refreshing(manager)
        first.awaitReached()
        val waiting = List(8) { index -> Call.refreshing(copiesOf(manager)[index % 3]).also { awaitWaiting(it.thread) } }

        first.open()
        second.awaitReached()
        second.open()
        assertThat(running.thrown()?.message).isEqualTo(if (works) null else "the API is down (1)")
        assertThat(waiting.map { it.thrown()?.message }).containsOnly(if (works) null else "the API is down (2)")
        assertThat(api.requests).hasValue(2)
        assertThat(logger.warnings).hasSize(if (works) 0 else 2)
    }

    @Test
    fun anInterruptedEvaluationStopsWaitingAndTheLoadGoesOn() {
        val gate = api.holdRequest(1)
        val load = Call.serving(manager)
        gate.awaitReached()
        val waiting = waitingEvaluations(1).single()

        waiting.thread.interrupt()
        assertThat(waiting.result()).isEqualTo(DEFAULT)
        assertThat(waiting.isInterrupted()).isTrue()
        gate.open()
        assertThat(load.result()).isEqualTo("v1")
        assertThat(load.isInterrupted()).isFalse()
        assertThat(logger.warnings).isEmpty()
    }

    @Test
    fun anInterruptedRefreshStopsWaitingAndThrows() {
        val gate = api.holdRequest(1)
        val load = Call.serving(manager)
        gate.awaitReached()
        val refresh = Call.refreshing(manager)
        awaitWaiting(refresh.thread)

        refresh.thread.interrupt()
        assertThat(refresh.thrown()).isInstanceOf(FetchRulesException::class.java).hasCauseInstanceOf(InterruptedException::class.java)
        assertThat(refresh.isInterrupted()).isTrue()
        gate.open()
        assertThat(load.result()).isEqualTo("v1")
        assertThat(api.requests).hasValue(1)
    }

    @Test
    fun whenTheLoadingThreadIsInterruptedAnotherOneLoads() {
        val gate = api.holdRequest(1)
        val load = Call.serving(manager)
        gate.awaitReached()
        val others = waitingEvaluations(5)

        load.thread.interrupt()
        assertThat(load.result()).isEqualTo(DEFAULT)
        assertThat(load.isInterrupted()).isTrue()
        assertResults("v2", others)
        assertThat(api.requests).hasValue(2)
        assertThat(logger.warnings).isEmpty()
    }

    @Test
    fun anInterruptedReloadStartsNoWait() {
        serve(manager)
        time.seconds(TTL + 1L)
        val gate = api.holdRequest(2)
        val reload = Call.serving(manager)
        gate.awaitReached()
        reload.thread.interrupt()

        assertThat(reload.result()).isEqualTo("v1")
        assertThat(serve(manager)).isEqualTo("v3")
    }

    @Test
    fun anInterruptedRefreshIsNotSharedAndStartsNoWait() {
        val gate = api.holdRequest(1)
        val refresh = Call.refreshing(manager)
        gate.awaitReached()
        val waiting = Call.refreshing(manager)
        awaitWaiting(waiting.thread)
        refresh.thread.interrupt()

        assertThat(refresh.thrown()).isInstanceOf(FetchRulesException::class.java)
        assertThat(refresh.isInterrupted()).isTrue()
        assertThat(waiting.thrown()).isNull()
        assertThat(serve(manager)).isEqualTo("v2")
        assertThat(logger.warnings).isEmpty()
    }

    /** Kotlin has no checked exceptions, so an app's own client or cache can let an InterruptedException out. */
    @Test
    fun anInterruptedExceptionFromTheAppsOwnCodeIsNotAFailedLoadEither() {
        api.answer = { throw InterruptedException("a test") }
        val evaluation = Call.serving(manager)
        assertThat(evaluation.result()).isEqualTo(DEFAULT)
        assertThat(evaluation.isInterrupted()).isTrue()
        assertThat(Call.refreshing(manager).thrown()).isInstanceOf(FetchRulesException::class.java)

        api.isUp()
        val interrupted = object : RecordingCache() {
            override fun get(key: String): String? = throw InterruptedException("a test")
        }
        val withCache = Call.serving(manager(api, interrupted, TTL, logger, time))
        withCache.result()
        assertThat(withCache.isInterrupted()).isTrue()
        assertThat(serve(manager)).isEqualTo("v4")
        assertThat(logger.warnings).isEmpty()
    }

    @ParameterizedTest
    @ValueSource(strings = ["OutOfMemoryError", "StackOverflowError"])
    fun afterAnErrorNobodyWaitsAndTheNextCallLoads(kind: String) {
        api.answer = {
            when {
                it > 1 -> rules("v$it")
                kind == "OutOfMemoryError" -> throw OutOfMemoryError("a test")
                else -> rules("v${overflow(1)}")
            }
        }
        val gate = api.holdRequest(1)
        val load = Call.serving(manager)
        gate.awaitReached()
        val others = waitingEvaluations(3)
        gate.open()

        assertThat(load.thrown()!!.javaClass.simpleName).isEqualTo(kind)
        assertResults("v2", others)
        assertThat(serve(manager)).isEqualTo("v2")
    }

    private fun overflow(depth: Int): Int = overflow(depth + 1) + 1

    @Test
    fun anErrorWhileSavingCostsNoRules() {
        val broken = object : RecordingCache() {
            override fun set(key: String, value: String, ttlSeconds: Long) = throw NoClassDefFoundError("a test")
        }
        val client = manager(api, broken, TTL, logger, time)

        assertThrows<NoClassDefFoundError> { serve(client) }
        assertThat(serve(client)).isEqualTo("v1")
        assertThat(api.requests).hasValue(1)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun aLoggerThatThrowsDoesNotGetInTheWay(works: Boolean) {
        val broken = object : Recorder() {
            override fun info(message: String) = throw IllegalStateException("no disk")

            override fun warn(message: String) = throw IllegalStateException("no disk")
        }
        val client = manager(api, cache, TTL, broken, time)
        if (works) {
            // A flag it can't read is logged too.
            api.answer = { RulesResponse("1", rules("v$it").flags!! + FlagData(key = "odd", type = FlagType.UNKNOWN)) }
            client.refreshRules()
            assertThat(serve(client)).isEqualTo("v1")
        } else {
            api.isDown()
            assertThat(serve(client)).isEqualTo(DEFAULT)
            assertThat(assertThrows<FetchRulesException> { client.refreshRules() }).hasMessage("the API is down (2)")
            assertThat(serve(client)).isEqualTo(DEFAULT)
            assertThat(api.requests).hasValue(2)
        }
    }

    @Test
    fun aCacheThatEvaluatesOrRefreshesDuringALoadGetsWhatThereIs() {
        val inside = mutableListOf<String>()
        lateinit var client: FlagManager
        val reentrant = object : RecordingCache() {
            private fun call() {
                inside += serve(client.withDefaults(DefaultsCollection()))
                assertThat(assertThrows<FetchRulesException> { client.refreshRules() }).hasMessageContaining("can't be called")
            }

            override fun get(key: String): String? {
                call()
                return super.get(key)
            }

            override fun set(key: String, value: String, ttlSeconds: Long) {
                call()
                super.set(key, value, ttlSeconds)
            }
        }
        client = manager(api, reentrant, TTL, logger, time)

        assertThat(Call.serving(client).result()).isEqualTo("v1")
        assertThat(inside).containsExactly(DEFAULT, "v1", "v1")
        inside.clear()
        time.seconds(TTL + 1L)
        assertThat(Call.serving(client).result()).isEqualTo("v2")
        assertThat(inside).containsExactly("v1", "v2", "v2")
        assertThat(api.requests).hasValue(2)
        assertThat(logger.warnings).isEmpty()
    }

    @Test
    fun aLoggerThatEvaluatesOrRefreshesDuringALoadGetsWhatThereIs() {
        val inside = mutableListOf<String>()
        lateinit var client: FlagManager
        val reentrant = object : Recorder() {
            override fun warn(message: String) {
                super.warn(message)
                inside += serve(client)
                client.refreshRules()
            }
        }
        client = manager(api, cache, TTL, reentrant, time)
        api.isDown()

        assertThat(Call.serving(client).result()).isEqualTo(DEFAULT)
        assertThat(inside).containsExactly(DEFAULT)
        assertThat(reentrant.warnings).hasSize(1)
        assertThat(api.requests).hasValue(1)
    }

    private companion object {
        const val TTL = 60
    }
}
