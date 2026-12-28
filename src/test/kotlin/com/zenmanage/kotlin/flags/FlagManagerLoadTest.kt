package com.zenmanage.kotlin.flags

import com.zenmanage.kotlin.cache.InMemoryCache
import com.zenmanage.kotlin.cache.NullCache
import com.zenmanage.kotlin.config.NullLogger
import com.zenmanage.kotlin.errors.EvaluationException
import com.zenmanage.kotlin.errors.FetchRulesException
import com.zenmanage.kotlin.rules.RuleEngine
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException
import java.net.ConnectException
import java.time.Duration

/** When a manager and its copies load the rules, and what they serve when that fails. */
class FlagManagerLoadTest {
    private val api = FakeApi()
    private val time = FakeTime()
    private val logger = Recorder()

    private fun managerWithTtl(ttl: Int) = manager(api, InMemoryCache(time.now), ttl, logger, time)

    /** The manager, copies made before anything was loaded, and new ones. */
    private fun assertAllServe(expected: String, manager: FlagManager, early: List<FlagManager>) {
        val all = early + manager + copiesOf(manager)
        assertThat(all.map(::serve)).containsOnly(expected)
    }

    @Test
    fun copiesShareTheRulesWhicheverLoadsThem() {
        val manager = managerWithTtl(3600)
        val early = copiesOf(manager)

        assertThat(serve(early[2])).isEqualTo("v1")
        assertAllServe("v1", manager, early)
        assertThat(api.requests).hasValue(1)

        early[0].refreshRules()
        assertAllServe("v2", manager, early)
        assertThat(api.requests).hasValue(2)
    }

    @Test
    fun theRulesAreLoadedAgainAfterTheTtl() {
        val manager = managerWithTtl(60)
        val early = copiesOf(manager)
        assertAllServe("v1", manager, early)

        time.seconds(59)
        assertAllServe("v1", manager, early)
        time.seconds(2)
        assertAllServe("v2", manager, early)
        assertThat(api.requests).hasValue(2)
    }

    @Test
    fun theOldRulesStayWhenTheReloadFails() {
        val manager = managerWithTtl(60)
        val early = copiesOf(manager)
        assertThat(serve(manager)).isEqualTo("v1")

        api.isDown()
        time.seconds(61)
        assertAllServe("v1", manager, early)
        assertThat(manager.all()).hasSize(1)
        assertThat(api.requests).hasValue(2)

        api.isUp()
        time.seconds(31)
        assertAllServe("v3", manager, early)
    }

    @ParameterizedTest
    @CsvSource("3600, 30", "10, 10", "0, 30", "-5, 30", "2147483647, 30")
    fun afterAFailedLoadNoEvaluationAsksUntilTheWaitIsOver(ttl: Int, wait: Long) {
        val manager = managerWithTtl(ttl)
        val early = copiesOf(manager)
        api.isDown()

        assertAllServe(DEFAULT, manager, early)
        assertThat(api.requests).hasValue(1)
        time.seconds(wait - 1)
        assertAllServe(DEFAULT, manager, early)
        assertThat(manager.all()).isEmpty()
        assertThat(api.requests).hasValue(1)
        time.seconds(2)
        assertAllServe(DEFAULT, manager, early)
        assertThat(api.requests).hasValue(2)
    }

    @ParameterizedTest
    @ValueSource(ints = [0, -5])
    fun withoutATtlRulesInMemoryNeverExpire(ttl: Int) {
        val manager = managerWithTtl(ttl)
        assertThat(serve(manager)).isEqualTo("v1")

        time.pass(Duration.ofDays(3650))
        time.moveWallClock(Duration.ofDays(-9999))
        assertThat(serve(manager)).isEqualTo("v1")
        manager.refreshRules()
        assertThat(serve(manager)).isEqualTo("v2")
        assertThat(api.requests).hasValue(2)
    }

    @Test
    fun theLongestTtlDoesNotOverflow() {
        val manager = managerWithTtl(Int.MAX_VALUE)
        assertThat(serve(manager)).isEqualTo("v1")

        time.pass(Duration.ofDays(3650))
        assertThat(serve(manager)).isEqualTo("v1")
        assertThat(api.requests).hasValue(1)
    }

    @Test
    fun refreshIgnoresTheWait() {
        val manager = managerWithTtl(3600)
        api.isDown()
        assertThat(serve(manager)).isEqualTo(DEFAULT)

        api.isUp()
        copiesOf(manager)[0].refreshRules()
        assertThat(serve(manager)).isEqualTo("v2")
    }

    @Test
    fun aFailedRefreshThrowsKeepsTheOldRulesAndStartsTheWaitAgain() {
        val manager = managerWithTtl(3600)
        val early = copiesOf(manager)
        assertThat(serve(manager)).isEqualTo("v1")
        api.isDown()

        assertThat(assertThrows<FetchRulesException> { manager.refreshRules() }).hasMessage("the API is down (2)")
        time.seconds(20)
        assertThrows<FetchRulesException> { early[0].refreshRules() }
        assertThat(api.requests).hasValue(3)

        time.seconds(29)
        assertAllServe("v1", manager, early)
        assertThat(api.requests).hasValue(3)

        // The cache still has v1, well within its TTL. The refresh was to replace it, so it must not be used.
        time.seconds(2)
        assertAllServe("v1", manager, early)
        assertThat(api.requests).hasValue(4)
        api.isUp()
        time.seconds(31)
        assertAllServe("v5", manager, early)
    }

    @Test
    fun aFailedFirstRefreshStartsTheWait() {
        val manager = managerWithTtl(3600)
        api.isDown()

        assertThrows<FetchRulesException> { manager.refreshRules() }
        assertThat(serve(manager)).isEqualTo(DEFAULT)
        assertThat(api.requests).hasValue(1)
    }

    @Test
    fun anyExceptionIsAFailedLoad() {
        for (unexpected in listOf(IllegalStateException("odd"), IOException("no route"))) {
            val manager = managerWithTtl(3600)
            api.requests.set(0)
            api.answer = { throw unexpected }

            assertThat(serve(manager)).isEqualTo(DEFAULT)
            assertThat(serve(manager)).isEqualTo(DEFAULT)
            assertThat(api.requests).hasValue(1)
            assertThat(assertThrows<Exception> { manager.refreshRules() }).isSameAs(unexpected)
        }
    }

    @Test
    fun allServesTheDefaultsCollectionWithoutRules() {
        val manager = managerWithTtl(3600)
        api.isDown()
        assertThat(manager.all()).isEmpty()

        val defaults = DefaultsCollection()
            .set("text", "a").set("on", true).set("count", 3).set("theme", mapOf("mode" to "dark")).set("nothing", null)
        val copy = manager.withDefaults(defaults)
        val all = copy.all()

        assertThat(all.map { it.key to it.type }).containsExactly(
            "text" to FlagType.STRING,
            "on" to FlagType.BOOLEAN,
            "count" to FlagType.NUMBER,
            "theme" to FlagType.JSON,
            "nothing" to FlagType.STRING
        )
        assertThat(all).isEqualTo(all.map { copy.single(it.key) })
        assertThat(api.requests).hasValue(1)
    }

    @Test
    fun allReturnsTheSameKindOfListWithAndWithoutRules() {
        val withRules = managerWithTtl(3600).all()
        api.isDown()
        val withoutRules = managerWithTtl(3600)
        val defaults = DefaultsCollection().set("a", 1).set("b", 2)

        // Java callers, and Kotlin ones that cast, can change it.
        for (all in listOf(withRules, withoutRules.withDefaults(defaults).all(), withoutRules.all())) {
            (all as MutableList<Flag>).addAll(flagsOf("mine"))
            all.removeAt(0)
        }
        assertThat(defaults.size()).isEqualTo(2)
    }

    @Test
    fun allNeverAddsDefaultsToRules() {
        val manager = managerWithTtl(60).withDefaults(DefaultsCollection().set("missing", "x"))
        assertThat(manager.all().map { it.key }).containsExactly("flag")

        api.isDown()
        time.seconds(61)
        assertThat(manager.all().map { it.key }).containsExactly("flag")

        api.answer = { RulesResponse(version = "1", flags = emptyList()) }
        manager.refreshRules()
        assertThat(manager.all()).isEmpty()
    }

    @Test
    fun aFlagWithoutAnyDefaultThrowsAndNamesTheLoadError() {
        val manager = managerWithTtl(3600)
        val cause = FetchRulesException(
            "Failed to fetch rules after retries", 503, FetchRulesException("API metadata request failed with status 503", 503)
        )
        api.answer = { throw cause }

        // The second one is during the wait.
        repeat(2) {
            val error = assertThrows<EvaluationException> { manager.single("flag") }
            assertThat(error).hasMessage(
                "Flag not found: flag (rules failed to load: Failed to fetch rules after retries: " +
                    "API metadata request failed with status 503)"
            )
            assertThat(error.cause).isSameAs(cause)
        }
        assertThat(api.requests).hasValue(1)

        api.isUp()
        manager.refreshRules()
        val error = assertThrows<EvaluationException> { manager.single("missing") }
        assertThat(error).hasMessage("Flag not found: missing").hasNoCause()
    }

    @Test
    fun aFailedLoadIsLoggedOnce() {
        val manager = managerWithTtl(60)
        api.isDown()
        repeat(3) { serve(manager) }
        assertThat(logger.warnings)
            .containsExactly("Failed to load rules, falling back to the configured defaults: the API is down (1)")

        api.isUp()
        manager.refreshRules()
        logger.warnings.clear()
        api.isDown()
        time.seconds(61)
        repeat(3) { serve(manager) }
        assertThat(logger.warnings).containsExactly("Failed to load rules, keeping the old rules: the API is down (3)")

        assertThrows<FetchRulesException> { manager.refreshRules() }
        assertThat(logger.warnings.drop(1)).containsExactly("Failed to load rules, keeping the old rules: the API is down (4)")
    }

    @Test
    fun theWarningSaysMoreThanAnExceptionWithoutAMessage() {
        api.answer = { throw FetchRulesException("Failed to fetch rules after retries", ConnectException()) }
        serve(managerWithTtl(60))

        assertThat(logger.warnings).containsExactly(
            "Failed to load rules, falling back to the configured defaults: Failed to fetch rules after retries: ConnectException"
        )
    }

    @Test
    fun withoutACacheTheRulesStayInMemory() {
        val manager = manager(api, NullCache(), 60, NullLogger(), time)
        assertThat(serve(manager)).isEqualTo("v1")
        assertThat(serve(manager)).isEqualTo("v1")

        time.seconds(61)
        api.isDown()
        assertThat(serve(manager)).isEqualTo("v1")
        assertThat(manager.all()).isNotEmpty()
        assertThat(api.requests).hasValue(2)
    }

    @Test
    fun theRealClocksWork() {
        val manager = FlagManager(api, InMemoryCache(), RuleEngine(), 3600, logger)
        assertThat(serve(manager)).isEqualTo("v1")
        assertThat(serve(manager)).isEqualTo("v1")
        assertThat(api.requests).hasValue(1)
    }

    // A device that slept, and clocks that were set.

    @Test
    fun rulesExpireWhileTheDeviceSleeps() {
        val manager = managerWithTtl(3600)
        assertThat(serve(manager)).isEqualTo("v1")

        time.moveWallClock(Duration.ofSeconds(3599))
        assertThat(serve(manager)).isEqualTo("v1")
        time.moveWallClock(Duration.ofSeconds(2))
        assertThat(serve(manager)).isEqualTo("v2")
        assertThat(serve(manager)).isEqualTo("v2")
        assertThat(api.requests).hasValue(2)
    }

    @Test
    fun theWaitEndsWhileTheDeviceSleeps() {
        val manager = managerWithTtl(3600)
        api.isDown()
        serve(manager)
        time.moveWallClock(Duration.ofSeconds(29))
        serve(manager)
        assertThat(api.requests).hasValue(1)

        api.isUp()
        time.moveWallClock(Duration.ofSeconds(2))
        assertThat(serve(manager)).isEqualTo("v2")
    }

    @ParameterizedTest
    @ValueSource(longs = [-400, 400])
    fun aWallClockThatWasSetCostsOneLoad(days: Long) {
        for (works in listOf(true, false)) {
            val manager = managerWithTtl(3600)
            api.isUp()
            serve(manager)
            api.requests.set(0)
            if (!works) {
                api.isDown()
            }

            time.moveWallClock(Duration.ofDays(days))
            repeat(3) { serve(manager) }
            time.seconds(29)
            serve(manager)
            assertThat(api.requests).hasValue(1)

            // From there the time counts as before.
            time.seconds(3600)
            serve(manager)
            assertThat(api.requests).hasValue(2)
        }
    }

    @Test
    fun aWallClockThatWasSetBackALittleDoesNotKeepTheRulesLonger() {
        val manager = managerWithTtl(60)
        serve(manager)
        time.moveWallClock(Duration.ofSeconds(-20))
        assertThat(serve(manager)).isEqualTo("v1")

        time.seconds(61)
        assertThat(serve(manager)).isEqualTo("v2")
    }

    // Flags that an app sets through the public SharedState.

    @Test
    fun managersOnOneSharedStateShareTheRulesAndTheWait() {
        val state = FlagManager.SharedState(time.surroundings)
        val managers = List(2) { manager(api, NullCache(), 60, logger, time, state) }

        assertThat(managers.map(::serve)).containsOnly("v1")
        api.isDown()
        time.seconds(61)
        assertThat(managers.map(::serve)).containsOnly("v1")
        assertThat(api.requests).hasValue(2)
        api.isUp()
        managers[0].refreshRules()
        assertThat(managers.map(::serve)).containsOnly("v3")
        assertThat(logger.warnings).hasSize(1)
    }

    @Test
    fun flagsThatTheAppSetsAreGoodForOneTtl() {
        val state = FlagManager.SharedState(time.surroundings)
        // Within its TTL, but from before the app set its flags.
        val cache = RecordingCache().apply { entries[KEY] = fileAskedAt("saved", time.now()) }
        time.seconds(5)
        state.flags = flagsOf("mine")
        val manager = manager(api, cache, 60, logger, time, state)

        time.seconds(54)
        assertThat(serve(manager)).isEqualTo("mine")
        assertThat(state.flags!!.map { it.key }).containsExactly("flag")
        time.seconds(5)
        assertThat(serve(manager)).isEqualTo("mine")
        assertThat(api.requests).hasValue(0)
        time.seconds(2)
        assertThat(serve(manager)).isEqualTo("v1")

        state.flags = flagsOf("mine again")
        assertThat(serve(manager)).isEqualTo("mine again")
        api.isDown()
        time.seconds(61)
        assertThat(serve(manager)).isEqualTo("mine again")
        assertThat(api.requests).hasValue(2)
    }

    @Test
    fun settingNoFlagsMakesTheNextEvaluationLoadThem() {
        val state = FlagManager.SharedState(time.surroundings)
        val manager = manager(api, NullCache(), 60, logger, time, state)
        serve(manager)

        state.flags = null
        assertThat(state.flags).isNull()
        assertThat(serve(manager)).isEqualTo("v2")

        // Not a way around the wait, though.
        api.isDown()
        assertThrows<FetchRulesException> { manager.refreshRules() }
        state.flags = null
        assertThat(serve(manager)).isEqualTo(DEFAULT)
        assertThat(api.requests).hasValue(3)
        time.seconds(31)
        api.isUp()
        assertThat(serve(manager)).isEqualTo("v4")
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun flagsThatTheAppSetsDuringALoadAreNewerThanTheLoad(works: Boolean) {
        val state = FlagManager.SharedState(time.surroundings)
        val manager = manager(api, RecordingCache(), 60, logger, time, state)
        if (!works) {
            api.isDown()
        }
        val gate = api.holdRequest(1)
        val load = Call.serving(manager)
        gate.awaitReached()

        state.flags = flagsOf("mine")
        gate.open()
        assertThat(load.result()).isEqualTo("mine")
        assertThat(serve(manager)).isEqualTo("mine")
        assertThat(api.requests).hasValue(1)
    }

    @Test
    fun aLoadStillServesWhenTheAppSetsNoFlagsDuringIt() {
        val state = FlagManager.SharedState(time.surroundings)
        val manager = manager(api, NullCache(), 60, logger, time, state)
        val gate = api.holdRequest(1)
        val load = Call.serving(manager)
        gate.awaitReached()

        state.flags = null
        gate.open()
        assertThat(load.result()).isEqualTo("v1")
        assertThat(serve(manager)).isEqualTo("v1")
    }
}
