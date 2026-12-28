package com.zenmanage.kotlin.flags

import com.zenmanage.kotlin.api.ApiClient
import com.zenmanage.kotlin.cache.InMemoryCache
import com.zenmanage.kotlin.config.Logger
import com.zenmanage.kotlin.context.Context
import com.zenmanage.kotlin.errors.EvaluationException
import com.zenmanage.kotlin.errors.FetchRulesException
import com.zenmanage.kotlin.rules.RuleEngine
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/** A rules file the SDK can't fully read: the flag it can't read is treated as missing, the rest are served. */
class TolerantParsingTest {
    private val good = """{"type":"string","key":"good","target":{"value":{"value":{"string":"control"}}},"rules":[]}"""

    private val warnings = mutableListOf<String>()

    private val logger = object : Logger {
        override fun debug(message: String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) {
            warnings += message
        }
        override fun error(message: String, throwable: Throwable) = Unit
    }

    /** A manager whose cache holds the file, with an API that can't be reached. */
    private fun cached(vararg flags: String): FlagManager {
        val cache = InMemoryCache()
        cache.set("zenmanage_rules_v3", file(*flags), 60)
        return manager(cache, StubApiClient(null))
    }

    private fun manager(cache: InMemoryCache, apiClient: ApiClient) =
        FlagManager(apiClient, cache, RuleEngine(), 60, logger)

    private fun file(vararg flags: String) = """{"version":"2026-02-24","flags":[${flags.joinToString(",")}]}"""

    private fun assertOnlyOddIsMissing(flags: FlagManager) {
        assertThat(flags.single("odd", "fallback").asString()).isEqualTo("fallback")
        assertThat(flags.single("good", "fallback").asString()).isEqualTo("control")
        assertThat(flags.all().map { it.key }).containsExactly("good")
    }

    @Test
    fun aFlagTheSdkCantReadIsTreatedAsMissing() {
        val oddFlags = listOf(
            // What the API sends for a flag with no published value.
            """{"type":"string","key":"odd","target":[],"rules":[]}""",
            """{"type":"string","key":"odd","rules":[]}""",
            """{"type":"string","key":"odd","target":null}""",
            """{"type":"string","key":"odd","target":"on"}""",
            """{"type":"string","key":"odd","target":{"value":[]}}""",
            """{"type":"string","key":"odd","target":{"value":{"value":{"duration":"PT5S"}}}}""",
            """{"type":"string","key":"odd","target":{"value":{"value":{"number":1}}}}""",
            """{"key":"odd","target":{"value":{"value":{"string":"x"}}}}""",
            """{"type":null,"key":"odd","target":{"value":{"value":{"string":"x"}}}}""",
            """{"type":"string","key":"odd","target":{"value":{"value":{"string":"x"}}},"rules":"none"}""",
            """{"type":"string","key":"odd","target":[],"rollout":{"percentage":"half","salt":"s"}}""",
        )

        oddFlags.forEach { odd ->
            assertOnlyOddIsMissing(cached(odd, good))
        }
    }

    @Test
    fun aFlagEntryThatIsNotAnObjectIsDropped() {
        val flags = cached("null", "7", "[]", good)

        assertThat(flags.all().map { it.key }).containsExactly("good")
    }

    @Test
    fun aMissingFlagWithoutADefaultThrowsAsNotFound() {
        val flags = cached("""{"type":"string","key":"odd","target":[]}""", good)

        assertThrows(EvaluationException::class.java) { flags.single("odd") }
    }

    @Test
    fun theSkippedFlagIsNamedInTheLog() {
        cached("""{"type":"string","key":"odd","target":[]}""", good).all()

        assertThat(warnings).anyMatch { it.contains("'odd'") }
        assertThat(warnings).noneMatch { it.contains("Failed to parse cached rules") }
    }

    @Test
    fun emptyValuesOfTheFlagTypeAreStillServed() {
        val flags = cached(
            """{"type":"string","key":"blank","target":{"value":{"value":{"string":""}}}}""",
            """{"type":"json","key":"list","target":{"value":{"value":{"json":[]}}}}""",
            """{"type":"boolean","key":"off","target":{"value":{"value":{"boolean":false}}}}""",
        )

        assertThat(flags.single("blank", "fallback").asString()).isEqualTo("")
        assertThat(flags.single("list", mapOf("a" to 1)).asJson()).isEqualTo(emptyList<Any?>())
        assertThat(flags.single("off", true).isEnabled()).isFalse()
        assertThat(flags.all()).hasSize(3)
    }

    @Test
    fun aRolloutCanSupplyTheValueOfAFlagWithNoBaseValue() {
        val flags = cached(
            """{"type":"string","key":"odd","target":[],"rules":[],"rollout":""" +
                """{"target":{"value":{"value":{"string":"new"}}},"rules":[],"percentage":100,"salt":"s"}}""",
        )

        assertThat(flags.withContext(Context("user", identifier = "u1")).single("odd", "fallback").asString())
            .isEqualTo("new")
        assertThat(flags.single("odd", "fallback").asString()).isEqualTo("fallback")
    }

    @Test
    fun aRuleWithNoValueDoesNotHideTheBaseValue() {
        val flags = cached(
            """{"type":"string","key":"ruled","target":{"value":{"value":{"string":"base"}}},""" +
                """"rules":[{"criteria":{"selector":"context","comparer":"equal","values":["u1"]},"value":[]}]}""",
        )

        assertThat(flags.withContext(Context("user", identifier = "u1")).single("ruled", "fallback").asString())
            .isEqualTo("base")
    }

    @Test
    fun aDownloadedFileAndItsCachedCopyBehaveTheSame() {
        val mapper = jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        val response = mapper.readValue(
            file("""{"type":"string","key":"odd","target":[]}""", """{"type":"string","key":"odd2","rules":7}""", good),
            RulesResponse::class.java,
        )
        val cache = InMemoryCache()

        listOf(StubApiClient(response), StubApiClient(null)).forEach { apiClient ->
            val flags = manager(cache, apiClient)

            assertThat(flags.single("odd", "fallback").asString()).isEqualTo("fallback")
            assertThat(flags.single("odd2", "fallback").asString()).isEqualTo("fallback")
            assertThat(flags.all().map { it.key }).containsExactly("good")
        }
    }

    @Test
    fun aFileWhoseFlagsAreNotAListIsStillRejected() {
        val cache = InMemoryCache()
        cache.set("zenmanage_rules_v3", """{"version":"1","flags":{}}""", 60)

        val flags = manager(cache, StubApiClient(null))

        assertThat(flags.all()).isEmpty()
        assertThrows(FetchRulesException::class.java) { flags.refreshRules() }
        assertThat(warnings).anyMatch { it.contains("Failed to parse cached rules") }
    }

    private fun baseWithRollout(rolloutTarget: String?, rules: String = "[]", percentage: Int = 100): String {
        val target = if (rolloutTarget == null) "" else """"target":$rolloutTarget,"""

        return """{"type":"string","key":"gradual","target":{"value":{"value":{"string":"base"}}},"rules":[],""" +
            """"rollout":{$target"rules":$rules,"percentage":$percentage,"salt":"s"}}"""
    }

    private fun gradual(flags: FlagManager) =
        flags.withContext(Context("user", identifier = "u1")).single("gradual", "fallback").asString()

    @Test
    fun aRolloutWithNoValueOfItsOwnIsIgnored() {
        listOf(
            "[]",
            "{}",
            "null",
            """{"value":null}""",
            """{"value":[]}""",
            """{"value":{}}""",
            """{"value":{"value":{}}}""",
            """{"value":{"value":{"duration":null}}}""",
            null,
        ).forEach { rolloutTarget ->
            assertThat(gradual(cached(baseWithRollout(rolloutTarget)))).describedAs("rollout target: $rolloutTarget").isEqualTo("base")
            assertThat(cached(baseWithRollout(rolloutTarget)).all().map { it.key }).containsExactly("gradual")
        }
    }

    @Test
    fun aFlagWithNoUsableValueIsLoggedUnlessItsRolloutCanServeIt() {
        val noBase = """{"type":"string","key":"%s","rules":[],"rollout":{"target":%s,"rules":[],"percentage":100,"salt":"s"}}"""
        val readable = """{"value":{"value":{"string":"new"}}}"""

        cached(noBase.format("valueless", "[]"), noBase.format("served", readable)).all()

        assertThat(warnings).anyMatch { it.contains("'valueless' has no usable value") }
        assertThat(warnings).noneMatch { it.contains("'served'") }

        warnings.clear()
        cached(baseWithRollout("[]")).all()

        assertThat(warnings).isEmpty()
    }

    @Test
    fun theRulesOfARolloutWithNoValueAreIgnoredToo() {
        val rules = """[{"criteria":{"selector":"context","comparer":"equal","values":["u1"]},"value":{"value":{"string":"rule"}}}]"""

        assertThat(gradual(cached(baseWithRollout("[]", rules)))).isEqualTo("base")
    }

    @Test
    fun aRolloutWithAValueStillServesItInsideTheRolloutOnly() {
        val rolloutTarget = """{"value":{"value":{"string":"new"}}}"""

        assertThat(gradual(cached(baseWithRollout(rolloutTarget, percentage = 100)))).isEqualTo("new")
        assertThat(gradual(cached(baseWithRollout(rolloutTarget, percentage = 0)))).isEqualTo("base")
    }

    @Test
    fun aRolloutValueTheSdkCantReadStillMakesTheFlagMissingForPeopleInsideIt() {
        val unreadable = """{"value":{"value":{"duration":"PT5S"}}}"""

        val inside = cached(baseWithRollout(unreadable, percentage = 100))
        assertThat(gradual(inside)).isEqualTo("fallback")
        assertThat(inside.withContext(Context("user", identifier = "u1")).all()).isEmpty()

        assertThat(gradual(cached(baseWithRollout(unreadable, percentage = 0)))).isEqualTo("base")
    }

    @Test
    fun aValueTheSdkCantReadIsStillUnreadableOnceItHasBeenThroughTheCache() {
        val mapper = jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        val response = mapper.readValue(
            file(baseWithRollout("""{"value":{"value":{"duration":"PT5S"}}}"""), baseWithRollout("[]").replace("gradual", "valueless")),
            RulesResponse::class.java,
        )
        val cache = InMemoryCache()

        listOf(StubApiClient(response), StubApiClient(null)).forEach { apiClient ->
            val flags = manager(cache, apiClient).withContext(Context("user", identifier = "u1"))

            assertThat(flags.single("gradual", "fallback").asString()).isEqualTo("fallback")
            assertThat(flags.single("valueless", "fallback").asString()).isEqualTo("base")
            assertThat(flags.all().map { it.key }).containsExactly("valueless")
        }
    }

    private class StubApiClient(private val response: RulesResponse?) : ApiClient(
        environmentToken = "srv_test",
        apiEndpoint = "https://example.invalid",
        logger = com.zenmanage.kotlin.config.NullLogger(),
        usageReportingEnabled = false,
        sdkVersion = "0",
        clientAgent = "test"
    ) {
        override fun getRules(): RulesResponse = response ?: throw FetchRulesException("unreachable")
    }
}
