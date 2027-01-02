package com.zenmanage.kotlin.flags

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.zenmanage.kotlin.api.ApiClient
import com.zenmanage.kotlin.cache.InMemoryCache
import com.zenmanage.kotlin.config.NullLogger
import com.zenmanage.kotlin.context.Attribute
import com.zenmanage.kotlin.context.Context
import com.zenmanage.kotlin.errors.FetchRulesException
import com.zenmanage.kotlin.rules.RuleEngine
import java.util.concurrent.CopyOnWriteArrayList
import java.util.stream.IntStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** When a flag from all() reports its usage: once, when its value is first read. */
class FlagManagerLazyUsageTest {
    private val api = ReportingApi()
    private val manager = FlagManager(api, InMemoryCache(), RuleEngine(), 3600, NullLogger())

    @Test
    fun `each way to read the value reports once`() {
        val reads = listOf<(Flag) -> Any>(
            Flag::isEnabled, Flag::getValue, Flag::asBool, Flag::asString, Flag::asNumber, Flag::asJson
        )

        for (read in reads) {
            api.reports.clear()
            val flag = text(manager)
            read(flag)
            read(flag)
            assertEquals(listOf(Report("text", null, null)), api.reports)
        }
    }

    @Test
    fun `nothing else reports`() {
        val flag = text(manager)
        val (version, type, key, name, target, rules, rollout) = flag

        assertEquals(flag, Flag(version, type, key, name, target, rules, rollout))
        assertEquals(flag.hashCode(), text(manager).hashCode())
        assertEquals(false, "$flag".contains("usageReport"))
        assertEquals("hello", MAPPER.valueToTree<JsonNode>(flag)["value"].asText())
        assertEquals("hello", flag.copy(name = "Mine").asString())
        assertEquals(emptyList<Report>(), api.reports)
    }

    @Test
    fun `jackson writes the same for a flag that reports and one that does not`() {
        val fromSingle = MAPPER.valueToTree<JsonNode>(manager.single("text"))

        assertEquals(fromSingle, MAPPER.valueToTree<JsonNode>(text(manager)))
        assertEquals(9, fromSingle.size(), "$fromSingle")
    }

    @Test
    fun `a flag reports once on any thread and each call of all starts over`() {
        val flag = text(manager)

        IntStream.range(0, 200).parallel().forEach { assertEquals("hello", flag.asString()) }
        assertEquals(1, api.reports.size)

        text(manager).asString()
        assertEquals(2, api.reports.size)
    }

    @Test
    fun `the report is the one single sends`() {
        val context = Context.single("user", "u-1", "Ada").addAttribute(Attribute("plan", mutableListOf("pro")))
        val fallback = mutableMapOf<String, Any?>("limits" to mutableListOf(1))
        val scoped = manager.withContext(context).withDefaults(DefaultsCollection().set("text", fallback))
        scoped.single("text").asString()
        val flag = text(scoped)

        context.addAttribute(Attribute("added", mutableListOf("later")))
        fallback["limits"] = listOf(2)
        flag.asString()

        assertEquals(2, api.reports.size)
        assertEquals(api.reports[0], api.reports[1])
    }

    @Test
    fun `flags from the defaults report`() {
        api.isDown = true

        val (flag) = manager.withDefaults(DefaultsCollection().set("limit", 5)).all()
        assertEquals(5.0, flag.asNumber())

        assertEquals(listOf(Report("limit", null, "5")), api.reports)
    }

    @Test
    fun `a default in an array or a set is reported as it was`() {
        val sizes = intArrayOf(1, 2)
        val tags = mutableSetOf("a")
        val flag = text(manager.withDefaults(DefaultsCollection().set("text", mapOf("sizes" to sizes, "tags" to tags))))

        sizes[0] = 9
        tags += "b"
        flag.asString()

        assertEquals("""{"sizes":[1,2],"tags":["a"]}""", api.reports.single().defaultValue)
    }

    @Test
    fun `a circular default does not fail all`() {
        val circular = mutableMapOf<String, Any>()
        circular["self"] = circular

        assertEquals(1, manager.withDefaults(DefaultsCollection().set("text", circular)).all().size)
    }

    @Test
    fun `an ApiClient that throws does not fail the read`() {
        api.fails = true

        assertEquals("hello", text(manager).asString())
        assertEquals(1, api.reports.size)
    }

    private fun text(manager: FlagManager): Flag = manager.all().first { it.key == "text" }

    /** What a report sends, encoded when it is made, as the ApiClient does. */
    private data class Report(val key: String, val context: String?, val defaultValue: String?)

    private class ReportingApi : ApiClient("srv_test", "https://example.invalid", NullLogger(), false, "0", "test") {
        val reports = CopyOnWriteArrayList<Report>()
        var isDown = false
        var fails = false

        override fun getRules(): RulesResponse {
            if (isDown) throw FetchRulesException("down", 503)
            return MAPPER.readValue(
                """{"version":"1","flags":[{"version":"1","type":"string","key":"text","name":"Text","rules":[],
                    "target":{"value":{"value":{"string":"hello"}}}}]}""",
                RulesResponse::class.java
            )
        }

        override fun reportUsage(key: String, context: Context?, defaultValue: Any?) {
            reports += Report(key, context?.let { encode(it.toMap()) }, defaultValue?.let(::encode))
            if (fails) throw IllegalStateException("broken client")
        }

        private fun encode(value: Any): String = MAPPER.writeValueAsString(value)
    }

    private companion object {
        val MAPPER = jacksonObjectMapper()
    }
}
