package com.zenmanage.kotlin.flags

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty

/**
 * An evaluated flag.
 *
 * A flag from [FlagManager.all] reports its usage the first time its value is read, with [isEnabled], [getValue] or one
 * of the `as` functions. Nothing else reports: not its properties, and not Jackson writing the flag as JSON. What
 * [copy] returns is a flag of your own, which never reports.
 */
public data class Flag(
    val version: String,
    val type: FlagType,
    val key: String,
    val name: String,
    val target: FlagTarget?,
    val rules: List<Rule>,
    val rollout: RolloutData?
) {
    // Not a constructor parameter, so it's no part of equals(), toString() or the public API. Transient, for
    // serializers that write fields.
    @Transient
    private var usageReport: UsageReport? = null

    /** This flag, with a report to send when its value is first read. */
    internal fun reportingWhenRead(send: () -> Unit): Flag = copy().also { it.usageReport = UsageReport(send) }

    private fun markRead() {
        usageReport?.sendOnce()
    }

    // What Jackson writes as "enabled" and "value", so that writing a flag as JSON is not a read.
    @JsonProperty("enabled")
    private fun enabled(): Boolean = type == FlagType.BOOLEAN && value() as? Boolean ?: false

    @JsonProperty("value")
    private fun value(): Any = target?.value?.value?.toKotlinValue() ?: ""

    @JsonIgnore
    public fun isEnabled(): Boolean {
        markRead()
        return enabled()
    }

    /**
     * Returns `true` for every non-boolean-typed flag, regardless of the underlying value —
     * including a `number` flag set to `0`, or a `string` flag set to `""`. This matches the
     * reference PHP SDK's documented cross-type coercion contract: calling the "wrong" accessor
     * never attempts a lossy conversion between types, it just returns a safe value, and for
     * `asBool()` specifically that safe value is unconditionally `true` for anything that isn't
     * itself a `boolean` flag. Use [isEnabled] when you specifically mean "is this boolean flag
     * on" — it returns `false` outright for any non-boolean flag instead.
     */
    public fun asBool(): Boolean {
        markRead()
        if (type != FlagType.BOOLEAN) {
            return true
        }
        return value() as? Boolean ?: false
    }

    /**
     * Returns the value of a `string`-typed flag. Called on any other flag type this returns `""`
     * (the safe zero value) instead of converting the value, so a `boolean` flag set to `true`
     * gives `""`, not `"true"`, and a `number` flag set to `42` gives `""`, not `"42.0"`.
     */
    public fun asString(): String {
        markRead()
        if (type != FlagType.STRING) {
            return ""
        }
        return value() as? String ?: ""
    }

    /**
     * Returns the value of a `number`-typed flag. Called on any other flag type this returns `0.0`
     * (the safe zero value) instead of converting the value, so a `boolean` flag set to `true`
     * gives `0.0`, not `1.0`, and a `string` flag set to `"42"` gives `0.0`, not `42.0`.
     */
    public fun asNumber(): Double {
        markRead()
        if (type != FlagType.NUMBER) {
            return 0.0
        }
        return (value() as? Number)?.toDouble() ?: 0.0
    }

    /**
     * Returns the decoded value of a `json`-typed flag. Both JSON objects and JSON arrays are
     * valid decoded shapes here: an object decodes to a `Map<String, Any?>`, an array decodes to
     * a `List<Any?>`, matching how the rest of the SDK already parses structured API values.
     *
     * Only recognizes this flag's own `json` value wrapper. Called on any other flag type — or on
     * a `json` flag whose decoded value isn't itself an object or array (a bare JSON scalar) — this
     * falls back to an empty map, the same "safe zero value" behavior `asString()`/`asNumber()` use
     * for their own types, rather than attempting a lossy conversion.
     */
    public fun asJson(): Any {
        markRead()
        return when (val value = target?.value?.value?.jsonValue) {
            is Map<*, *> -> value
            is List<*> -> value
            else -> emptyMap<String, Any?>()
        }
    }

    @JsonIgnore
    public fun getValue(): Any {
        markRead()
        return value()
    }

    public companion object {
        public fun fromData(data: FlagData): Flag {
            return Flag(
                version = data.version,
                type = data.type,
                key = data.key,
                name = data.name,
                target = data.target,
                rules = data.rules ?: emptyList(),
                rollout = data.rollout
            )
        }
    }
}
