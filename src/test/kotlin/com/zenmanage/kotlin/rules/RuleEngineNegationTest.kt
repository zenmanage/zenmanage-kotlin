package com.zenmanage.kotlin.rules

import com.fasterxml.jackson.databind.ObjectMapper
import com.zenmanage.kotlin.context.Attribute
import com.zenmanage.kotlin.context.Context
import com.zenmanage.kotlin.flags.Rule
import com.zenmanage.kotlin.flags.RuleCondition
import com.zenmanage.kotlin.flags.RuleValue
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** A negated rule is the exact opposite of its positive form whenever there is something to compare. */
class RuleEngineNegationTest {
    private val engine = RuleEngine()

    @Test
    fun everyValueOfAnAttributeIsCompared() {
        val context = Context.single("user", "u-1").addAttribute(Attribute("groups", listOf("staff", "beta")))

        listOf(
            Triple("in", """["staff"]""", true),
            Triple("notin", """["staff"]""", false),
            Triple("notin", """["ops"]""", true),
            Triple("notin", """["ops", "beta"]""", false),
            Triple("equal", """["staff"]""", true),
            Triple("equal", """["beta"]""", true),
            Triple("notequal", """["beta"]""", false),
            Triple("notequal", """["ops"]""", true),
            Triple("contains", """["bet"]""", true),
            Triple("notcontains", """["bet"]""", false),
            Triple("notcontains", """["ops"]""", true),
            Triple("startswith", """["bet"]""", true),
            Triple("notstartswith", """["bet"]""", false),
            Triple("notstartswith", """["ops"]""", true),
            Triple("endswith", """["eta"]""", true),
            Triple("notendswith", """["eta"]""", false),
            Triple("notendswith", """["ops"]""", true)
        ).forEach { (comparer, values, expected) ->
            assertThat(matchesAttribute(comparer, values, context)).describedAs("$comparer $values").isEqualTo(expected)
        }
    }

    @Test
    fun onlyNegatedComparersAndIsNullMatchWithoutAnAttributeValue() {
        val missing = Context.single("user", "u-1")
        val empty = Context.single("user", "u-1").addAttribute(Attribute("groups", emptyList()))
        val expectations = listOf("equal", "in", "contains", "startswith", "endswith", "gt", "gte", "lt", "lte", "notnull")
            .associateWith { false } +
            listOf("notequal", "notin", "notcontains", "notstartswith", "notendswith", "isnull").associateWith { true }

        expectations.forEach { (comparer, expected) ->
            assertThat(matchesAttribute(comparer, """["1"]""", missing)).describedAs("$comparer missing").isEqualTo(expected)
            assertThat(matchesAttribute(comparer, """["1"]""", empty)).describedAs("$comparer empty").isEqualTo(expected)
        }
    }

    @Test
    fun aContextRuleIsNegatedExactly() {
        listOf(
            Triple("user", "alice", true),
            Triple("user", "bob", false),
            Triple("organization", "acme", false),
            Triple("organization", "alice", false)
        ).forEach { (type, identifier, listed) ->
            val context = Context.single(type, identifier)

            mapOf("equal" to listed, "in" to listed, "notequal" to !listed, "notin" to !listed)
                .forEach { (comparer, expected) ->
                    assertThat(matchesContext(comparer, ALICE, context))
                        .describedAs("$comparer $type $identifier").isEqualTo(expected)
                }
        }
    }

    @Test
    fun aContextWithoutAnIdentifierMatchesNoContextOrSegmentRule() {
        val organizationOnly = """[{"identifier": "acme", "type": "organization"}]"""

        listOf(null, "", "   ").forEach { identifier ->
            val context = Context(type = "user", identifier = identifier)

            MEMBERSHIP.forEach { comparer ->
                listOf(
                    "context" to ALICE,
                    "context" to organizationOnly,
                    "segment" to ALICE,
                    "segment" to "[]"
                ).forEach { (selector, values) ->
                    assertThat(matches(selector, null, comparer, values, context))
                        .describedAs("$selector $comparer $values '$identifier'").isFalse
                }
            }
        }
    }

    @Test
    fun aContextRuleWithoutTargetsNeverMatches() {
        listOf(
            "",
            """, "values": null""",
            """, "values": []""",
            """, "values": 7""",
            """, "values": [7]""",
            """, "values": [null]""",
            """, "values": [{}]""",
            """, "values": [{"type": "organization"}]"""
        ).forEach { values ->
            MEMBERSHIP.forEach { comparer ->
                val json = """{"selector": "context", "comparer": "$comparer"$values}"""

                assertThat(matchesCondition(json, Context.single("user", "alice"))).describedAs("$comparer$values").isFalse
            }
        }
    }

    @Test
    fun notInNeverMatchesAListedContext() {
        val targets = """[{"identifier": "alice", "type": "user"}, {"identifier": "bob", "type": "user"}]"""

        mapOf("alice" to true, "bob" to true, "carol" to false).forEach { (identifier, listed) ->
            val context = Context.single("user", identifier)

            assertThat(matchesContext("in", targets, context)).describedAs("in $identifier").isEqualTo(listed)
            assertThat(matchesContext("notin", targets, context)).describedAs("notin $identifier").isEqualTo(!listed)
        }
    }

    @Test
    fun notEqualIsTheOppositeOfEqualOverSeveralTargets() {
        val targets = """[
            {"identifier": "acme", "type": "organization"},
            {"identifier": "alice", "type": "user"},
            {"identifier": "bob", "type": "user"}
        ]"""

        mapOf("alice" to true, "bob" to false, "carol" to false).forEach { (identifier, equal) ->
            val context = Context.single("user", identifier)

            assertThat(matchesContext("equal", targets, context)).describedAs("equal $identifier").isEqualTo(equal)
            assertThat(matchesContext("notequal", targets, context)).describedAs("notequal $identifier").isEqualTo(!equal)
        }
    }

    @Test
    fun anUntypedTargetAppliesToEveryContextType() {
        listOf("""["alice"]""", """[{"identifier": "alice"}]""", """[{"identifier": "alice", "type": null}]""")
            .forEach { targets ->
                mapOf("equal" to true, "in" to true, "notequal" to false, "notin" to false)
                    .forEach { (comparer, listed) ->
                        assertThat(matchesContext(comparer, targets, Context.single("organization", "alice")))
                            .describedAs("$comparer $targets alice").isEqualTo(listed)
                        assertThat(matchesContext(comparer, targets, Context.single("organization", "acme")))
                            .describedAs("$comparer $targets acme").isEqualTo(!listed)
                    }
            }
    }

    @Test
    fun otherComparersStayUnmatchedWhenNoTargetApplies() {
        listOf("contains", "notcontains", "startswith", "notstartswith", "endswith", "notendswith", "gt", "unknown")
            .forEach { comparer ->
                assertThat(matchesContext(comparer, ALICE, Context.single("organization", "acme")))
                    .describedAs(comparer).isFalse
            }
    }

    private fun matchesAttribute(comparer: String, values: String, context: Context): Boolean =
        matches("attribute", "groups", comparer, values, context)

    private fun matchesContext(comparer: String, values: String, context: Context): Boolean =
        matches("context", null, comparer, values, context)

    private fun matches(selector: String, subtype: String?, comparer: String, values: String, context: Context): Boolean {
        val selectorSubtype = subtype?.let { "\"$it\"" } ?: "null"
        val json = """{"selector": "$selector", "selector_subtype": $selectorSubtype, "comparer": "$comparer", "values": $values}"""

        return matchesCondition(json, context)
    }

    private fun matchesCondition(json: String, context: Context): Boolean {
        val rule = Rule(criteria = ObjectMapper().readValue(json, RuleCondition::class.java), value = RuleValue())

        return engine.evaluate(listOf(rule), context) != null
    }

    private companion object {
        const val ALICE = """[{"identifier": "alice", "type": "user"}]"""
        val MEMBERSHIP = listOf("equal", "in", "notequal", "notin")
    }
}
