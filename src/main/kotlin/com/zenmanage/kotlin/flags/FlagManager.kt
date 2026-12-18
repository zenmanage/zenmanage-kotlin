package com.zenmanage.kotlin.flags

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.zenmanage.kotlin.api.ApiClient
import com.zenmanage.kotlin.cache.Cache
import com.zenmanage.kotlin.config.Logger
import com.zenmanage.kotlin.context.Context
import com.zenmanage.kotlin.errors.EvaluationException
import com.zenmanage.kotlin.rollout.RolloutBucketer
import com.zenmanage.kotlin.rules.RuleEngine

public class FlagManager(
    private val apiClient: ApiClient,
    private val cache: Cache,
    private val ruleEngine: RuleEngine,
    private val cacheTtlSeconds: Int,
    private val logger: Logger,
    private val sharedState: SharedState = SharedState(),
    private val context: Context = Context("anonymous"),
    private val defaults: DefaultsCollection = DefaultsCollection(),
    private val objectMapper: ObjectMapper = jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
) {
    public fun all(): List<Flag> {
        ensureRulesLoaded()
        return sharedState.flags.orEmpty()
            .filter { it.type != FlagType.UNKNOWN }
            .map(::evaluateFlag)
            .filter(::hasUsableValue)
    }

    public fun single(key: String): Flag = single(key, null)

    public fun single(key: String, defaultValue: Any?): Flag {
        val evaluated = loadFlagsOrFallBackToDefaults()
            .firstOrNull { it.key == key && it.type != FlagType.UNKNOWN }
            ?.let(::evaluateFlag)
            ?.takeIf(::hasUsableValue)
        if (evaluated != null) {
            reportUsage(key, usageContext(), resolveEffectiveDefault(key, defaultValue))
            return evaluated
        }

        if (defaultValue != null) {
            reportUsage(key, usageContext(), defaultValue)
            return createFlagFromDefault(key, defaultValue)
        }

        if (defaults.has(key)) {
            val fallbackDefault = defaults.get(key)
            reportUsage(key, usageContext(), fallbackDefault)
            return createFlagFromDefault(key, fallbackDefault)
        }

        throw EvaluationException("Flag not found: $key")
    }

    public fun withContext(newContext: Context): FlagManager {
        return FlagManager(apiClient, cache, ruleEngine, cacheTtlSeconds, logger, sharedState, newContext, defaults, objectMapper)
    }

    public fun withDefaults(newDefaults: DefaultsCollection): FlagManager {
        return FlagManager(apiClient, cache, ruleEngine, cacheTtlSeconds, logger, sharedState, context, newDefaults, objectMapper)
    }

    public fun reportUsage(key: String, usageContext: Context?, defaultValue: Any? = null): Unit {
        apiClient.reportUsage(key, usageContext, defaultValue)
    }

    public fun refreshRules(): Unit {
        logger.info("Refreshing rules from API")
        loadRulesFromApi()
    }

    private fun resolveEffectiveDefault(key: String, defaultValue: Any?): Any? {
        if (defaultValue != null) {
            return defaultValue
        }
        return if (defaults.has(key)) defaults.get(key) else null
    }

    private fun usageContext(): Context? {
        if (context.type == "anonymous" && context.name == null && context.identifier == null && context.getAttributes().isEmpty()) {
            return null
        }
        return context
    }

    /**
     * Load the current flag set, falling back to an empty list (so [single] falls through to its
     * own default handling) if rule-loading fails outright — for example an unreachable/invalid
     * environment key. Mirrors the reference PHP SDK's `loadFlagsOrFallBackToDefaults()`: an
     * inline or [DefaultsCollection] default supplied to [single] must still be served even when
     * the rules fetch itself throws, rather than that exception propagating out of [single].
     */
    private fun loadFlagsOrFallBackToDefaults(): List<Flag> {
        return runCatching {
            ensureRulesLoaded()
            sharedState.flags.orEmpty()
        }.getOrElse { e ->
            logger.warn("Failed to load rules, falling back to configured defaults: ${e.message}")
            emptyList()
        }
    }

    @Synchronized
    private fun ensureRulesLoaded(): Unit {
        if (sharedState.flags != null) {
            return
        }

        cache.get(CACHE_KEY)?.let { cached ->
            runCatching {
                objectMapper.readValue(cached, RulesResponse::class.java)
            }.onSuccess { cachedResponse ->
                val cachedFlags = cachedResponse.flags
                if (cachedFlags != null) {
                    val flags = cachedFlags.map(Flag::fromData)
                    logUnreadableFlags(flags)
                    sharedState.flags = flags
                    return
                }
            }.onFailure {
                logger.warn("Failed to parse cached rules")
            }
        }

        loadRulesFromApi()
    }

    private fun loadRulesFromApi(): Unit {
        val response = apiClient.getRules()
        val flags = response.flags.orEmpty().map(Flag::fromData)
        logUnreadableFlags(flags)
        sharedState.flags = flags

        runCatching {
            cache.set(CACHE_KEY, objectMapper.writeValueAsString(response), cacheTtlSeconds.toLong())
        }.onFailure {
            logger.warn("Failed to serialize rules for cache")
        }
    }

    private fun logUnreadableFlags(flags: List<Flag>): Unit {
        flags.forEach { flag ->
            if (flag.type == FlagType.UNKNOWN) {
                logger.warn("Flag '${flag.key}' can't be read; falling back to the caller's default value")
            } else if (!hasContent(flag.rollout?.target) && !hasUsableValue(flag)) {
                logger.warn("Flag '${flag.key}' has no usable value; falling back to the caller's default value")
            }
        }
    }

    /**
     * Whether the flag holds a value of its own type. A flag without one, such as a flag with no
     * published value, is served like a missing flag. Call this on an evaluated flag: a rollout or
     * a rule can supply the value.
     */
    private fun hasUsableValue(flag: Flag): Boolean {
        val value = flag.target?.value?.value ?: return false

        return when (flag.type) {
            FlagType.BOOLEAN -> value.booleanValue != null
            FlagType.STRING -> value.stringValue != null
            FlagType.NUMBER -> value.numberValue != null
            FlagType.JSON -> value.jsonValue != null
            FlagType.UNKNOWN -> false
        }
    }

    private fun hasContent(target: FlagTarget?): Boolean = target?.value?.value?.hasContent() == true

    private fun evaluateFlag(flag: Flag): Flag {
        var target = flag.target
        var rules = flag.rules

        // A rollout with no value of its own is ignored, rules and all. One whose value this release
        // can't read still counts: the flag is then missing for the contexts it serves.
        val rollout = flag.rollout?.takeIf { hasContent(it.target) }
        if (rollout != null) {
            val inBucket = RolloutBucketer.isInBucket(rollout.salt, context.identifier, rollout.percentage)
            if (inBucket) {
                target = rollout.target
                rules = rollout.rules ?: emptyList()
            }
        }

        if (rules.isEmpty()) {
            return flag.copy(target = target, rules = rules)
        }

        val matchedRule = ruleEngine.evaluate(rules, context)
        if (matchedRule?.value?.value != null) {
            val remappedTarget = mapRuleValueOntoTarget(target, matchedRule.value!!)
            return flag.copy(target = remappedTarget, rules = rules)
        }

        return flag.copy(target = target, rules = rules)
    }

    private fun mapRuleValueOntoTarget(target: FlagTarget?, ruleValue: RuleValue): FlagTarget {
        return FlagTarget(
            version = target?.version,
            expiredAt = target?.expiredAt,
            publishedAt = target?.publishedAt,
            scheduledAt = target?.scheduledAt,
            value = TargetValue(
                version = ruleValue.version,
                value = ruleValue.value
            )
        )
    }

    private fun createFlagFromDefault(key: String, defaultValue: Any?): Flag {
        val type = when (defaultValue) {
            is Boolean -> FlagType.BOOLEAN
            is Number -> FlagType.NUMBER
            is Map<*, *> -> FlagType.JSON
            is List<*> -> FlagType.JSON
            else -> FlagType.STRING
        }

        val target = FlagTarget(
            value = TargetValue(
                value = RawFlagValue.fromKotlinValue(defaultValue)
            )
        )

        return Flag(
            version = "1",
            type = type,
            key = key,
            name = key,
            target = target,
            rules = emptyList(),
            rollout = null
        )
    }

    public class SharedState {
        var flags: List<Flag>? = null
    }

    private companion object {
        private const val CACHE_KEY: String = "zenmanage_rules"
    }
}
