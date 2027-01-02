package com.zenmanage.kotlin.flags

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.zenmanage.kotlin.cache.Cache
import com.zenmanage.kotlin.cache.FileSystemCache
import com.zenmanage.kotlin.cache.InMemoryCache
import com.zenmanage.kotlin.errors.FetchRulesException
import com.zenmanage.kotlin.rules.RuleEngine
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path
import java.time.Duration

/** What the SDK keeps in its cache, and what another process or a restart makes of it. */
class FlagManagerSavedRulesTest {
    private val api = FakeApi()
    private val time = FakeTime()
    private val logger = Recorder()
    private val cache = RecordingCache()

    @TempDir
    lateinit var directory: Path

    /** An app that starts now, with whatever the cache has. */
    private fun start(with: Cache, ttl: Int = TTL) = manager(api, with, ttl, logger, time)

    private fun sdkCache(backend: String): Cache =
        if (backend == "memory") InMemoryCache(time.now) else FileSystemCache(directory, time.now)

    private fun saved(): JsonNode = jacksonObjectMapper().readTree(cache.entries[KEY])

    private fun savedValue(): String = saved().at("/flags/0/target/value/value/string").asText()

    @ParameterizedTest
    @ValueSource(strings = ["memory", "filesystem"])
    fun aRestartWithinTheTtlUsesTheSavedRulesForTheRestOfIt(backend: String) {
        val saved = sdkCache(backend)
        serve(start(saved))
        time.seconds(TTL - 10L)

        val restarted = start(saved)
        assertThat(serve(restarted)).isEqualTo("v1")
        assertThat(api.requests).hasValue(1)
        time.seconds(11)
        assertThat(serve(restarted)).isEqualTo("v2")
    }

    @ParameterizedTest
    @CsvSource(
        "memory, 1, v1", "filesystem, 1, v1",
        "memory, 2591990, v1", "filesystem, 2591990, v1",
        "memory, 2592001, default", "filesystem, 2592001, default"
    )
    fun aRestartPastTheTtlAsksTheApiAndKeepsTheSavedRulesWhenThatFails(backend: String, pastTtl: Long, expected: String) {
        val saved = sdkCache(backend)
        serve(start(saved))
        time.seconds(TTL + pastTtl)

        api.isDown()
        val restarted = start(saved)
        assertThat(serve(restarted)).isEqualTo(expected)
        assertThat(api.requests).hasValue(2)
        val served = if (expected == "v1") "keeping the old rules" else "falling back to the configured defaults"
        assertThat(logger.warnings).containsExactly("Failed to load rules, $served: the API is down (2)")
        time.seconds(29)
        assertThat(serve(restarted)).isEqualTo(expected)
        assertThat(api.requests).hasValue(2)

        api.isUp()
        assertThat(serve(start(saved))).isEqualTo("v3")
    }

    @Test
    fun anEntrySaysWhenTheApiWasAskedAndOutlivesTheTtl() {
        api.answer = {
            time.seconds(7)
            rules("v1")
        }
        val asked = time.now()
        serve(start(cache))

        assertThat(cache.calls).containsExactly("get $KEY", "get $KEY", "set $KEY ${TTL + THIRTY_DAYS}")
        assertThat(saved().get("zenmanage_asked_at").asDouble()).isEqualTo(asked / 1000.0)
        assertThat(savedValue()).isEqualTo("v1")
    }

    @ParameterizedTest
    @CsvSource("0, 2592000", "-5, 2592000", "2147483647, 2150075647")
    fun theLifetimeOfAnEntryForUnusualTtls(ttl: Int, lifetime: Long) {
        serve(start(cache, ttl))

        assertThat(cache.calls).contains("set $KEY $lifetime")
    }

    @Test
    fun theEntriesOfOlderReleasesAreNeitherReadNorWritten() {
        cache.entries["zenmanage_rules_v2"] = file("old")
        cache.entries["zenmanage_rules"] = file("older")

        val manager = start(cache)
        assertThat(serve(manager)).isEqualTo("v1")
        manager.refreshRules()

        assertThat(cache.calls.map { it.split(" ")[1] }).containsOnly(KEY)
        assertThat(cache.entries).containsEntry("zenmanage_rules_v2", file("old")).containsEntry("zenmanage_rules", file("older"))
    }

    @Test
    fun anEntryWithoutATimeCountsAsNew() {
        cache.entries[KEY] = file("mine")
        val manager = start(cache)

        assertThat(serve(manager)).isEqualTo("mine")
        time.seconds(TTL - 1L)
        assertThat(serve(manager)).isEqualTo("mine")
        assertThat(api.requests).hasValue(0)

        // After that it is as old as any other rules.
        time.seconds(2)
        assertThat(serve(manager)).isEqualTo("v1")
    }

    @Test
    fun withoutATtlSavedRulesOnlyServeAnOutage() {
        serve(start(cache, 0))

        assertThat(serve(start(cache, 0))).isEqualTo("v2")
        api.isDown()
        assertThat(serve(start(cache, 0))).isEqualTo("v2")
        assertThat(api.requests).hasValue(3)
    }

    @ParameterizedTest
    @ValueSource(strings = ["\"yesterday\"", "true", "-3", "{}", "1e999", "99999999999"])
    fun anEntryWithATimeThatMakesNoSenseIsOld(askedAt: String) {
        cache.entries[KEY] = file("odd", ""","zenmanage_asked_at":$askedAt""")
        api.isDown()
        assertThat(serve(start(cache))).isEqualTo("odd")
        assertThat(api.requests).hasValue(1)

        api.isUp()
        assertThat(serve(start(cache))).isEqualTo("v2")
        assertThat(savedValue()).isEqualTo("v2")
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "null", "[]", "\"text\"", "{}", "{\"flags\":null}", "{\"flags\":", "{\"flags\":{}}"])
    fun anEntryThatCannotBeReadIsReplaced(entry: String) {
        cache.entries[KEY] = entry

        assertThat(serve(start(cache))).isEqualTo("v1")
        assertThat(savedValue()).isEqualTo("v1")
        assertThat(logger.warnings).hasSizeLessThanOrEqualTo(1).allMatch { it.contains("rules") }
    }

    /** An app can pass an ObjectMapper of its own, and Jackson refuses unknown fields unless told otherwise. */
    @Test
    fun anObjectMapperThatRefusesUnknownFieldsReadsTheEntry() {
        val strict = List(2) {
            FlagManager(
                api, cache, RuleEngine(), TTL, logger, FlagManager.SharedState(time.surroundings), objectMapper = jacksonObjectMapper()
            )
        }
        assertThat(strict.map(::serve)).containsExactly("v1", "v1")
        assertThat(api.requests).hasValue(1)
        assertThat(logger.warnings).isEmpty()
    }

    @Test
    fun aReloadUsesNewerRulesThatAnotherProcessSaved() {
        val manager = start(cache)
        assertThat(serve(manager)).isEqualTo("v1")
        time.seconds(TTL - 10L)
        start(cache).refreshRules()
        time.seconds(11)

        assertThat(serve(manager)).isEqualTo("v2")
        assertThat(api.requests).hasValue(2)
        time.seconds(TTL - 10L)
        assertThat(serve(manager)).isEqualTo("v3")
    }

    @Test
    fun aFailedReloadUsesNewerRulesThatAnotherProcessSaved() {
        val manager = start(cache)
        assertThat(serve(manager)).isEqualTo("v1")
        time.seconds(1)
        start(cache).refreshRules()
        time.seconds(TTL + 1L)

        api.isDown()
        assertThat(serve(manager)).isEqualTo("v2")
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun aSlowLoadDoesNotPutOlderRulesBack(isRefresh: Boolean) {
        val slow = start(cache)
        val gate = api.holdRequest(1)
        val load = if (isRefresh) Call.refreshing(slow) else Call.serving(slow)
        gate.awaitReached()

        time.seconds(40)
        start(cache).refreshRules()
        gate.open()
        load.result()

        assertThat(savedValue()).isEqualTo("v2")
        assertThat(serve(slow)).isEqualTo("v2")
        assertThat(api.requests).hasValue(2)
        assertThat(logger.warnings).isEmpty()
    }

    @ParameterizedTest
    @CsvSource("3600, 3, v3", "0, 2, v2")
    fun newerRulesOfAnotherProcessAreUsedForTheRestOfTheirTtl(ttl: Int, requests: Int, expected: String) {
        val slow = start(cache, ttl)
        val gate = api.holdRequest(1)
        val load = Call.refreshing(slow)
        gate.awaitReached()
        time.seconds(1)
        start(cache, ttl).refreshRules()
        time.seconds(50)
        gate.open()
        load.result()

        time.seconds(TTL - 51L)
        assertThat(serve(slow)).isEqualTo("v2")
        time.seconds(2)
        assertThat(serve(slow)).isEqualTo(expected)
        assertThat(api.requests).hasValue(requests)
    }

    @ParameterizedTest
    @CsvSource("30, theirs", "31, v1")
    fun aTimeInTheFutureOnlyCountsWhenTwoClocksCanDifferByIt(ahead: Long, expected: String) {
        api.answer = {
            cache.entries[KEY] = fileAskedAt("theirs", time.now() + ahead * 1000)
            rules("v1")
        }

        start(cache).refreshRules()
        assertThat(savedValue()).isEqualTo(expected)
    }

    @Test
    fun aClockThatWasSetBackDoesNotBringTheReplacedRulesBack() {
        val manager = start(cache)
        assertThat(serve(manager)).isEqualTo("v1")

        time.moveWallClock(Duration.ofSeconds(-20))
        manager.refreshRules()
        assertThat(serve(manager)).isEqualTo("v2")
        assertThat(savedValue()).isEqualTo("v2")

        time.moveWallClock(Duration.ofDays(-400))
        manager.refreshRules()
        assertThat(serve(manager)).isEqualTo("v3")
        assertThat(savedValue()).isEqualTo("v3")
    }

    /** The cache then still has them, and they can say they are newer than what is in memory. */
    @ParameterizedTest
    @CsvSource("-2, false", "-2 0, false", "-2 3 -2, false", "-2, true", "-2 0, true")
    fun replacedRulesStayAwayWhenSavingTheNewerOnesFailed(clockChangesInHours: String, restarts: Boolean) {
        var isFull = false
        val cache = object : RecordingCache() {
            override fun set(key: String, value: String, ttlSeconds: Long) {
                check(!isFull) { "disk full" }
                super.set(key, value, ttlSeconds)
            }
        }
        val first = start(cache)
        assertThat(serve(first)).isEqualTo("v1")
        isFull = true
        val manager = if (restarts) start(cache) else first

        val changes = clockChangesInHours.split(" ")
        changes.forEach {
            time.moveWallClock(Duration.ofHours(it.toLong()))
            time.seconds(1)
            manager.refreshRules()
        }
        val newest = "v${changes.size + 1}"
        assertThat(serve(manager)).isEqualTo(newest)
        api.isDown()
        // By now they don't say that they are from the future.
        time.seconds(2L * TTL)
        assertThat(serve(manager)).isEqualTo(newest)
    }

    @Test
    fun aFailedFirstRefreshUsesSavedRulesAndTheNextLoadStillAsks() {
        serve(start(cache))
        val restarted = start(cache)
        api.isDown()

        assertThrows<FetchRulesException> { restarted.refreshRules() }
        assertThat(serve(restarted)).isEqualTo("v1")
        assertThat(api.requests).hasValue(2)
        time.seconds(31)
        assertThat(serve(restarted)).isEqualTo("v1")
        assertThat(api.requests).hasValue(3)
    }

    @Test
    fun afterAFailedRefreshSavedRulesFromBeforeItAreNotUsedUntilTheApiAnswers() {
        val manager = start(cache)
        assertThat(serve(manager)).isEqualTo("v1")
        time.seconds(1)
        start(cache).refreshRules()
        api.isDown()
        assertThrows<FetchRulesException> { manager.refreshRules() }

        // The cache has v2, which is newer than v1 and within its TTL, but older than the refresh.
        repeat(2) { round ->
            time.seconds(31)
            assertThat(serve(manager)).isEqualTo("v1")
            assertThat(api.requests).hasValue(4 + round)
        }
        api.isUp()
        time.seconds(31)
        assertThat(serve(manager)).isEqualTo("v6")
    }

    @ParameterizedTest
    @MethodSource("brokenCaches")
    fun aBrokenCacheCostsNoRulesAndIsLoggedOnceForEachLoad(broken: Cache) {
        val manager = start(broken)

        assertThat(serve(manager)).isEqualTo("v1")
        assertThat(serve(manager)).isEqualTo("v1")
        assertThat(logger.warnings).hasSize(1).allMatch { it.contains("rules from the cache") || it.contains("rules to the cache") }

        manager.refreshRules()
        assertThat(serve(manager)).isEqualTo("v2")
        assertThat(logger.warnings).hasSize(2)

        api.isDown()
        time.seconds(TTL + 1L)
        assertThat(serve(manager)).isEqualTo("v2")
        assertThat(manager.all()).isNotEmpty()
        assertThat(api.requests).hasValue(3)
    }

    @Test
    fun aBrokenCacheInAnOutageServesTheDefaults() {
        api.isDown()
        assertThat(serve(start(brokenCaches().first()))).isEqualTo(DEFAULT)
        assertThat(logger.warnings).hasSize(2)
    }

    companion object {
        private const val TTL = 3600
        private const val THIRTY_DAYS = 30L * 24 * 3600

        private open class UnwritableCache : RecordingCache() {
            override fun set(key: String, value: String, ttlSeconds: Long) = throw IllegalStateException("no connection")
        }

        @JvmStatic
        fun brokenCaches(): List<Cache> = listOf(
            object : UnwritableCache() {
                override fun get(key: String): String? = throw IllegalStateException("no connection")
            },
            UnwritableCache()
        )
    }
}
