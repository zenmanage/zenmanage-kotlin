package com.zenmanage.kotlin.rules

import com.zenmanage.kotlin.context.Context
import com.zenmanage.kotlin.flags.IdentifierMatching
import com.zenmanage.kotlin.flags.Rule
import com.zenmanage.kotlin.flags.RuleCondition

public class RuleEngine {
    /**
     * Returns the first rule that matches the context, lowest `position` first.
     *
     * The rules payload isn't guaranteed to arrive in `position` order, so the engine orders them
     * itself, the same as the Swift, PHP, Ruby, and Flutter SDKs. Rules without a `position` count
     * as `0`, and rules that share a position keep their payload order.
     */
    public fun evaluate(rules: List<Rule>, context: Context): Rule? = evaluate(rules, context, IdentifierMatching.Raw)

    /**
     * As above, for the rules of a file that lists the identifiers of its `context` and `segment` rules the
     * way [identifiers] says.
     */
    internal fun evaluate(rules: List<Rule>, context: Context, identifiers: IdentifierMatching): Rule? {
        val subject = Subject(context, identifiers)
        return rules.sortedBy { it.position ?: 0 }.firstOrNull { evaluateRule(it, subject) }
    }

    /** The context being evaluated, with its identifier in the form the rules list identifiers in. */
    private class Subject(val context: Context, private val identifiers: IdentifierMatching) {
        /** Whether it has one is decided on the identifier as it was set, before anything is hashed. */
        val hasIdentifier: Boolean = !context.identifier.isNullOrBlank()

        /** Null when the rules' identifiers can't be matched. Made once, however many rules ask. */
        val listedIdentifier: String? by lazy { context.identifier?.let(identifiers::listedForm) }

        val isHashed: Boolean = identifiers != IdentifierMatching.Raw
    }

    private fun evaluateRule(rule: Rule, subject: Subject): Boolean {
        val clauses = rule.clauses
        if (!clauses.isNullOrEmpty()) {
            return clauses.all { evaluateClause(it, subject) }
        }

        rule.criteria?.let { return evaluateClause(it, subject) }
        return true
    }

    @Suppress("UNCHECKED_CAST")
    private fun evaluateClause(clause: RuleCondition, subject: Subject): Boolean {
        val context = subject.context
        if (clause.attribute == "context" || clause.attribute == "segment") {
            return evaluateContextClause(clause, subject)
        }

        val attribute = context.getAttribute(clause.attribute)
        if (attribute == null) {
            return clause.operator in setOf("isnull", "notequal", "notin", "notcontains", "notstartswith", "notendswith")
        }
        val attributeValues = attribute.values
        if (clause.operator == "isnull") return attributeValues.all { it.isEmpty() }
        if (clause.operator == "notnull") return attributeValues.any { it.isNotEmpty() }
        val clauseValues = toStringList(clause.value)
        return evaluateByOperator(clause.operator, attributeValues, clauseValues)
    }

    @Suppress("UNCHECKED_CAST")
    private fun evaluateContextClause(clause: RuleCondition, subject: Subject): Boolean {
        val context = subject.context
        // Without an identifier, or when the file's identifiers can't be matched, no rule on them
        // matches, negated or not.
        if (!subject.hasIdentifier) return false
        val identifier = subject.listedIdentifier ?: return false
        val matchingIdentifiers = mutableListOf<String>()

        when (val value = clause.value) {
            is String -> matchingIdentifiers += value
            is List<*> -> {
                value.forEach { item ->
                    when (item) {
                        is String -> matchingIdentifiers += item
                        is Map<*, *> -> {
                            val targetId = item["identifier"]?.toString()
                            val targetType = item["type"]?.toString()
                            if (targetId != null && (targetType == null || targetType == context.type)) {
                                matchingIdentifiers += targetId
                            }
                        }
                    }
                }
            }

            is Map<*, *> -> {
                val targetId = value["identifier"]?.toString()
                val targetType = value["type"]?.toString()
                if (targetId != null && (targetType == null || targetType == context.type)) {
                    matchingIdentifiers += targetId
                }
            }
        }

        // A digest only says whether two identifiers are the same, so no other comparison means
        // anything against a hashed list.
        if (subject.isHashed && clause.operator !in membershipOperators) {
            return false
        }

        // A segment's values are its member list, so every one of them counts. An empty list is
        // an empty segment, which leaves everyone outside it.
        val matchesMembers = if (clause.attribute == "segment") membershipOperators[clause.operator] else null
        if (matchesMembers != null) {
            // A missing or unreadable member list isn't an empty segment: nothing matches it.
            return isMemberList(clause.value) && (identifier in matchingIdentifiers) == matchesMembers
        }

        if (matchingIdentifiers.isEmpty()) {
            // No target applies to this context's type, so notequal and notin, the opposites of
            // equal and in, match. A rule that lists no target at all matches nothing.
            return membershipOperators[clause.operator] == false && hasTarget(clause.value)
        }

        return evaluateByOperator(clause.operator, listOf(identifier), matchingIdentifiers)
    }

    private fun hasTarget(value: Any?): Boolean =
        if (value is List<*>) value.any(::isMember) else isMember(value)

    private fun isMemberList(value: Any?): Boolean =
        if (value is List<*>) value.all(::isMember) else isMember(value)

    private fun isMember(item: Any?): Boolean =
        item is String || (item is Map<*, *> && item["identifier"] != null)

    private fun evaluateByOperator(operator: String, values: List<String>, clauseValues: List<String>): Boolean {
        return when (operator) {
            "equal" -> evaluateEquals(values, clauseValues)
            "notequal" -> !evaluateEquals(values, clauseValues)
            "contains" -> evaluateContains(values, clauseValues)
            "notcontains" -> !evaluateContains(values, clauseValues)
            "in" -> evaluateIn(values, clauseValues)
            "notin" -> !evaluateIn(values, clauseValues)
            "startswith" -> evaluateStartsWith(values, clauseValues)
            "notstartswith" -> !evaluateStartsWith(values, clauseValues)
            "endswith" -> evaluateEndsWith(values, clauseValues)
            "notendswith" -> !evaluateEndsWith(values, clauseValues)
            "gt" -> evaluateGreaterThan(values, clauseValues)
            "gte" -> evaluateGreaterThanOrEqual(values, clauseValues)
            "lt" -> evaluateLessThan(values, clauseValues)
            "lte" -> evaluateLessThanOrEqual(values, clauseValues)
            else -> false
        }
    }

    private fun toStringList(value: Any?): List<String> {
        return when (value) {
            null -> emptyList()
            is String -> listOf(value)
            is List<*> -> value.filterIsInstance<String>()
            else -> emptyList()
        }
    }

    private fun evaluateEquals(values: List<String>, targets: List<String>): Boolean {
        val target = targets.firstOrNull() ?: return false
        return values.any { it == target }
    }

    private fun evaluateContains(values: List<String>, targets: List<String>): Boolean {
        val target = targets.firstOrNull() ?: return false
        return values.any { it.contains(target) }
    }

    private fun evaluateIn(values: List<String>, targets: List<String>): Boolean {
        return values.any { it in targets }
    }

    private fun evaluateStartsWith(values: List<String>, targets: List<String>): Boolean {
        val target = targets.firstOrNull() ?: return false
        return values.any { it.startsWith(target) }
    }

    private fun evaluateEndsWith(values: List<String>, targets: List<String>): Boolean {
        val target = targets.firstOrNull() ?: return false
        return values.any { it.endsWith(target) }
    }

    private fun evaluateGreaterThan(values: List<String>, targets: List<String>): Boolean {
        val target = targets.firstOrNull()?.toDoubleOrNull() ?: return false
        return values.any { (it.toDoubleOrNull() ?: Double.NEGATIVE_INFINITY) > target }
    }

    private fun evaluateGreaterThanOrEqual(values: List<String>, targets: List<String>): Boolean {
        val target = targets.firstOrNull()?.toDoubleOrNull() ?: return false
        return values.any { (it.toDoubleOrNull() ?: Double.NEGATIVE_INFINITY) >= target }
    }

    private fun evaluateLessThan(values: List<String>, targets: List<String>): Boolean {
        val target = targets.firstOrNull()?.toDoubleOrNull() ?: return false
        return values.any { (it.toDoubleOrNull() ?: Double.POSITIVE_INFINITY) < target }
    }

    private fun evaluateLessThanOrEqual(values: List<String>, targets: List<String>): Boolean {
        val target = targets.firstOrNull()?.toDoubleOrNull() ?: return false
        return values.any { (it.toDoubleOrNull() ?: Double.POSITIVE_INFINITY) <= target }
    }

    private companion object {
        /** Membership operators, each with whether it matches those listed (true) or everyone else. */
        val membershipOperators: Map<String, Boolean> =
            mapOf("equal" to true, "in" to true, "notequal" to false, "notin" to false)
    }
}
