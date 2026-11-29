package com.zenmanage.kotlin.rules

import com.fasterxml.jackson.databind.ObjectMapper
import com.zenmanage.kotlin.context.Context
import com.zenmanage.kotlin.flags.Rule
import com.zenmanage.kotlin.flags.RuleCondition
import com.zenmanage.kotlin.flags.RuleValue
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class RuleEngineSegmentTest {
    private val engine = RuleEngine()

    @Test
    fun equalAndInMatchEveryMemberOfASegment() {
        listOf("equal", "in").forEach { comparer ->
            listOf("a", "b", "c").forEach { member ->
                assertThat(matches(comparer, MEMBERS, user(member))).describedAs("$comparer $member").isTrue
            }
            assertThat(matches(comparer, MEMBERS, user("z"))).describedAs("$comparer z").isFalse
        }
    }

    @Test
    fun notEqualAndNotInMatchOnlyContextsOutsideASegment() {
        listOf("notequal", "notin").forEach { comparer ->
            listOf("a", "b", "c").forEach { member ->
                assertThat(matches(comparer, MEMBERS, user(member))).describedAs("$comparer $member").isFalse
            }
            assertThat(matches(comparer, MEMBERS, user("z"))).describedAs("$comparer z").isTrue
        }
    }

    @Test
    fun anEmptySegmentContainsNobody() {
        mapOf("equal" to false, "in" to false, "notequal" to true, "notin" to true).forEach { (comparer, expected) ->
            assertThat(matches(comparer, "[]", user("a"))).describedAs(comparer).isEqualTo(expected)
        }
    }

    @Test
    fun aMemberOfAnotherContextTypeIsIgnored() {
        val members = """[{"identifier": "a", "type": "user"}]"""
        val organization = Context.single("organization", "a")

        mapOf("equal" to false, "in" to false, "notequal" to true, "notin" to true).forEach { (comparer, expected) ->
            assertThat(matches(comparer, members, organization)).describedAs(comparer).isEqualTo(expected)
        }
    }

    @Test
    fun aContextWithoutAnIdentifierNeverMatches() {
        listOf("equal", "in", "notequal", "notin").forEach { comparer ->
            assertThat(matches(comparer, MEMBERS, Context(type = "user"))).describedAs(comparer).isFalse
        }
    }

    private fun user(identifier: String): Context = Context.single("user", identifier)

    private fun matches(comparer: String, values: String, context: Context): Boolean {
        val json = """{"selector": "segment", "comparer": "$comparer", "values": $values}"""
        val rule = Rule(criteria = ObjectMapper().readValue(json, RuleCondition::class.java), value = RuleValue())

        return engine.evaluate(listOf(rule), context) != null
    }

    private companion object {
        /** The flag JSON lists every segment member as a value. */
        const val MEMBERS = """[
            {"identifier": "a", "type": "user"},
            {"identifier": "b", "type": "user"},
            {"identifier": "c", "type": null}
        ]"""
    }
}
