package com.zenmanage.kotlin.rules

import com.fasterxml.jackson.databind.ObjectMapper
import com.zenmanage.kotlin.context.Context
import com.zenmanage.kotlin.flags.Rule
import com.zenmanage.kotlin.flags.RuleCondition
import com.zenmanage.kotlin.flags.RuleValue

/** Whether a rule with only this criteria, written as flag JSON, matches the context. */
internal fun RuleEngine.matchesCondition(json: String, context: Context): Boolean {
    val rule = Rule(criteria = ObjectMapper().readValue(json, RuleCondition::class.java), value = RuleValue())

    return evaluate(listOf(rule), context) != null
}
