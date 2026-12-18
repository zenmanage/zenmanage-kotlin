package com.zenmanage.kotlin.flags

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty

public data class RawFlagValue(
    // A key that is not set is not written, so a wrapper that holds nothing is still empty once the
    // file has been through the cache.
    @field:JsonProperty("boolean")
    @field:JsonInclude(JsonInclude.Include.NON_NULL)
    var booleanValue: Boolean? = null,
    @field:JsonProperty("string")
    @field:JsonInclude(JsonInclude.Include.NON_NULL)
    var stringValue: String? = null,
    @field:JsonProperty("number")
    @field:JsonInclude(JsonInclude.Include.NON_NULL)
    var numberValue: Double? = null,
    /**
     * The decoded value for a `json`-typed flag. Jackson deserializes a JSON object into a
     * `Map<String, Any?>` and a JSON array into a `List<Any?>` here, matching how [RuleCondition]
     * already handles arbitrary structured values elsewhere in this SDK. Deliberately excluded
     * from [toKotlinValue]'s fallback chain — [com.zenmanage.kotlin.flags.Flag.asJson] reads it
     * directly so that [com.zenmanage.kotlin.flags.Flag.asString]/[com.zenmanage.kotlin.flags.Flag.asNumber]
     * keep returning their documented safe zero value for `json`-typed flags instead of a stringified map.
     */
    @field:JsonProperty("json")
    @field:JsonInclude(JsonInclude.Include.NON_NULL)
    var jsonValue: Any? = null
) {
    /**
     * Keys this SDK release doesn't know, such as `{"duration": "PT5S"}`. Kept, and written back with
     * the rest, so a value it can't read is not mistaken for an empty one, including after a round
     * trip through the cache.
     */
    @get:JsonAnyGetter
    internal val unknownValues: MutableMap<String, Any?> = LinkedHashMap()

    @JsonAnySetter
    internal fun setUnknownValue(key: String, value: Any?) {
        unknownValues[key] = value
    }

    /**
     * Whether the wrapper holds anything at all, readable or not. An empty wrapper is a rollout or a
     * rule with no value of its own; a wrapper with a value this release can't read has content. A
     * key set to `null` holds nothing, known or not.
     */
    internal fun hasContent(): Boolean =
        booleanValue != null || stringValue != null || numberValue != null || jsonValue != null || unknownValues.values.any { it != null }


    public fun toKotlinValue(): Any {
        return booleanValue ?: stringValue ?: numberValue ?: ""
    }

    public companion object {
        public fun fromKotlinValue(value: Any?): RawFlagValue {
            return when (value) {
                is Boolean -> RawFlagValue(booleanValue = value)
                is Number -> RawFlagValue(numberValue = value.toDouble())
                is Map<*, *> -> RawFlagValue(jsonValue = value)
                is List<*> -> RawFlagValue(jsonValue = value)
                null -> RawFlagValue(stringValue = "")
                else -> RawFlagValue(stringValue = value.toString())
            }
        }
    }
}
