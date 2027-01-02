package com.zenmanage.kotlin.flags

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.zenmanage.kotlin.api.ApiClient
import com.zenmanage.kotlin.cache.Cache
import com.zenmanage.kotlin.config.Logger
import com.zenmanage.kotlin.context.Context
import com.zenmanage.kotlin.errors.EvaluationException
import com.zenmanage.kotlin.rollout.RolloutBucketer
import com.zenmanage.kotlin.rules.RuleEngine
import java.util.concurrent.atomic.AtomicReference

private val DEFAULTS_MAPPER: ObjectMapper = jacksonObjectMapper()

/**
 * Loads, caches, and evaluates flags against a context and defaults.
 *
 * A manager and every copy made from it with [withContext] or [withDefaults] share the rules, so one load serves them all.
 */
public class FlagManager private constructor(
    private val apiClient: ApiClient,
    private val ruleEngine: RuleEngine,
    private val ruleStore: RuleStore,
    private val context: Context,
    private val defaults: DefaultsCollection
) {
    /**
     * @param cacheTtlSeconds how long the rules are used before they are loaded again. With 0 or less they never expire,
     *     and only [refreshRules] replaces them.
     * @param sharedState what this manager and its copies share. Another manager with the same one shares it too.
     */
    public constructor(
        apiClient: ApiClient,
        cache: Cache,
        ruleEngine: RuleEngine,
        cacheTtlSeconds: Int,
        logger: Logger,
        sharedState: SharedState = SharedState(),
        context: Context = Context("anonymous"),
        defaults: DefaultsCollection = DefaultsCollection(),
        objectMapper: ObjectMapper = jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    ) : this(
        apiClient,
        ruleEngine,
        RuleStore(apiClient, cache, cacheTtlSeconds, logger, sharedState, objectMapper),
        context,
        defaults
    )

    /**
     * Evaluates every flag in the rules.
     *
     * If the rules can't be loaded and there are no old ones, this returns the entries of the defaults collection, or an
     * empty list without one. With rules, it never adds defaults for flags they don't have.
     *
     * This reports no usage. Each flag reports it once, when its value is first read, with the context and the default
     * of this call.
     *
     * On Android's main thread it returns at once with what there is, as [single] does.
     */
    public fun all(): List<Flag> {
        val rules = ruleStore.current().rules
        val flags = if (rules == null) {
            defaults.keys().map { createFlagFromDefault(it, defaults.get(it)) }
        } else {
            evaluateAll(rules)
        }

        // A copy, because the app can change its context before it reads a flag.
        val reportedContext = usageContext()?.let { Context.fromMap(it.toMap()) }
        return flags.map { reportingWhenRead(it, reportedContext) }
    }

    private fun evaluateAll(rules: LoadedRules): List<Flag> =
        rules.flags
            .filter { it.type != FlagType.UNKNOWN }
            .map { evaluateFlag(it, rules.identifiers) }
            .filter(::hasUsableValue)

    private fun reportingWhenRead(flag: Flag, reportedContext: Context?): Flag {
        val defaultValue = copyOf(resolveEffectiveDefault(flag.key, null))
        return flag.reportingWhenRead {
            // A read must not fail because of its report. An app's own ApiClient can throw.
            runCatching { apiClient.reportUsage(flag.key, reportedContext, defaultValue) }
        }
    }

    /**
     * What a report sends, also if the app changes the object it uses as a default. One that can't be written as JSON
     * stays as it is, and the report leaves it out, as the one from [single] does.
     */
    private fun copyOf(defaultValue: Any?): Any? = when (defaultValue) {
        null, is String, is Number, is Boolean -> defaultValue
        is JsonNode -> defaultValue.deepCopy<JsonNode>()
        else -> runCatching<Any> { DEFAULTS_MAPPER.valueToTree<JsonNode>(defaultValue) }.getOrDefault(defaultValue)
    }

    /**
     * Evaluates one flag. A flag that is missing is served its default from the defaults collection.
     *
     * @throws EvaluationException when the flag is missing and has no default. If the last load of the rules failed, the
     *     message says why, and the cause is the error of that load.
     */
    public fun single(key: String): Flag = single(key, null)

    /**
     * Evaluates one flag. A flag that is missing is served [defaultValue], or its default from the defaults collection if
     * that is null.
     *
     * Rules that can't be loaded never make this throw. It goes on with the old rules, or without any.
     *
     * The call that finds no rules, or rules older than the cache TTL, loads them and waits for that. Android's main
     * thread never does: there, the load runs on another thread, and this returns the old value or the default. Without
     * rules in memory, it reads the cache there and uses saved rules, however old they are.
     *
     * @throws EvaluationException when the flag is missing and has no default. If the last load of the rules failed, the
     *     message says why, and the cause is the error of that load.
     */
    public fun single(key: String, defaultValue: Any?): Flag {
        val state = ruleStore.current()
        val rules = state.rules
        val evaluated = rules?.flags
            ?.firstOrNull { it.key == key && it.type != FlagType.UNKNOWN }
            ?.let { evaluateFlag(it, rules.identifiers) }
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

        val loadError = state.error ?: throw EvaluationException("Flag not found: $key")
        throw EvaluationException("Flag not found: $key (rules failed to load: ${RuleStore.reason(loadError)})")
            .apply { initCause(loadError) }
    }

    /** A copy that evaluates for another context. It shares the rules with this manager. */
    public fun withContext(newContext: Context): FlagManager =
        FlagManager(apiClient, ruleEngine, ruleStore, newContext, defaults)

    /** A copy with other defaults. It shares the rules with this manager. */
    public fun withDefaults(newDefaults: DefaultsCollection): FlagManager =
        FlagManager(apiClient, ruleEngine, ruleStore, context, newDefaults)

    public fun reportUsage(key: String, usageContext: Context?, defaultValue: Any? = null): Unit {
        apiClient.reportUsage(key, usageContext, defaultValue)
    }

    /**
     * Loads the rules from the API now, for this manager and every copy that shares its rules.
     *
     * The request is always made after this was called, so if a load is in progress, this waits for it first. Calls that
     * wait at the same time share one request.
     *
     * @throws com.zenmanage.kotlin.errors.FetchRulesException when the rules can't be loaded, the thread is interrupted,
     *     or this is called on Android's main thread. Flags keep the values they had. After a failed load, evaluations
     *     wait before they ask the API again.
     */
    public fun refreshRules(): Unit {
        ruleStore.refresh()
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

    private fun evaluateFlag(flag: Flag, identifiers: IdentifierMatching): Flag {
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

        val matchedRule = ruleEngine.evaluate(rules, context, identifiers)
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

    /** The rules that a manager shares with its copies, and what it needs to load them only when it should. */
    public class SharedState internal constructor(internal val surroundings: Surroundings) {
        public constructor() : this(Surroundings())

        private val currentState = AtomicReference(stateFromNow(null, goodFor = 0))

        internal val state: RulesState get() = currentState.get()

        internal val lastLoad: AtomicReference<Load> =
            AtomicReference(Load(0, isRefresh = false).apply { end() })

        /**
         * The times of rules that were replaced with ones that seem older, because the clock was set back. The cache can
         * still have them, when saving what replaced them failed. Only the load in progress changes it.
         */
        @Volatile
        internal var replacedTimes: List<Long> = emptyList()
            private set

        internal fun rememberReplaced(rules: LoadedRules?, askedAt: Long) {
            replacedTimes = (replacedTimes + listOfNotNull(rules?.askedAt)).filter { it > askedAt }
        }

        /**
         * The flags of the rules in memory. Setting them says the file lists identifiers as they are, and that they are
         * new: they are used until the cache TTL has passed. Setting null means there are none, so the next evaluation
         * loads them, unless a load has just failed.
         */
        public var flags: List<Flag>?
            get() = state.rules?.flags
            set(value) {
                if (value != null) {
                    val rules = LoadedRules(value, IdentifierMatching.Raw, askedAt = surroundings.wallTime())
                    currentState.set(stateFromNow(rules, RulesState.ONE_TTL))
                } else {
                    currentState.updateAndGet { it.copy(rules = null, goodFor = if (it.error == null) 0 else it.goodFor) }
                }
            }

        /** Replaces the state for a load that found [expected]. What it replaces it with, or null if the state stays. */
        internal fun replace(expected: RulesState?, next: RulesState): RulesState? {
            while (true) {
                val now = state
                val replacement = (if (now === expected) next else next.over(now)) ?: return null
                if (currentState.compareAndSet(now, replacement)) {
                    return replacement
                }
            }
        }

        /** Replaces the state if it has no rules. A load, or the app, can have put newer ones there. */
        internal fun addRules(withRules: (RulesState) -> RulesState) {
            currentState.updateAndGet { if (it.rules == null) withRules(it) else it }
        }

        private fun stateFromNow(rules: LoadedRules?, goodFor: Long) =
            RulesState(rules, surroundings.nanoTime(), surroundings.wallTime(), goodFor)
    }
}

/**
 * Whether the flag holds a value of its own type. A flag without one, such as a flag with no published value, is served
 * like a missing flag. Call this on an evaluated flag: a rollout or a rule can supply the value.
 */
internal fun hasUsableValue(flag: Flag): Boolean {
    val value = flag.target?.value?.value ?: return false

    return when (flag.type) {
        FlagType.BOOLEAN -> value.booleanValue != null
        FlagType.STRING -> value.stringValue != null
        FlagType.NUMBER -> value.numberValue != null
        FlagType.JSON -> value.jsonValue != null
        FlagType.UNKNOWN -> false
    }
}

internal fun hasContent(target: FlagTarget?): Boolean = target?.value?.value?.hasContent() == true
