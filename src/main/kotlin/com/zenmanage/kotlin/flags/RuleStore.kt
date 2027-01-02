package com.zenmanage.kotlin.flags

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.zenmanage.kotlin.api.ApiClient
import com.zenmanage.kotlin.cache.Cache
import com.zenmanage.kotlin.config.Logger
import com.zenmanage.kotlin.config.safely
import com.zenmanage.kotlin.errors.FetchRulesException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loads the rules for a flag manager and all its copies, when they are due.
 *
 * - One load runs at a time, on the thread of the caller that needs it. Only Android's main thread leaves it to a
 *   thread of its own, and never waits. All it does itself is read the cache, when there are no rules in memory.
 * - Without rules, evaluations wait for the load in progress. With rules, only the evaluation that starts a reload
 *   waits for it. The others use the old rules.
 * - After a failed load, evaluations use the old rules, or the defaults, and don't ask again until a wait is over.
 * - A refresh always asks the API after it was called, so it waits for the load in progress to end. Refreshes that
 *   wait at the same time share the next load.
 * - A load that is cut off, by an interrupt or an [Error], is not a failed load. The next caller, or one that waits,
 *   starts another.
 *
 * What the managers share is in [shared], so two that are built on the same [FlagManager.SharedState] also take turns.
 */
internal class RuleStore(
    private val apiClient: ApiClient,
    private val cache: Cache,
    private val cacheTtlSeconds: Int,
    private val logger: Logger,
    private val shared: FlagManager.SharedState,
    private val objectMapper: ObjectMapper
) {
    private val surroundings: Surroundings = shared.surroundings

    /** How long loaded rules are good for, in nanoseconds. With a TTL of 0 or less they never expire. */
    private val lifetime: Long = if (cacheTtlSeconds > 0) TimeUnit.SECONDS.toNanos(cacheTtlSeconds.toLong()) else FOREVER
    private val failedLoadWait: Long = minOf(TimeUnit.SECONDS.toNanos(FAILED_LOAD_WAIT_SECONDS), lifetime)

    /** The rules to evaluate with, loaded first when they are due. */
    fun current(): RulesState {
        val now = shared.state
        return when {
            now.rules != null && !isDue(now) -> now
            surroundings.isMainThread() -> onMainThread()
            else -> loadIfDue()
        }
    }

    private fun loadIfDue(): RulesState {
        while (true) {
            // Read before the state: if this load has ended and is still the last one further down, no load can have
            // changed the state in between.
            val last = shared.lastLoad.get()
            val isSettled = last.isSettled
            val now = shared.state
            // The cache or the logger can evaluate a flag during a load, on the same thread. It gets what there is,
            // since the load can't go on until it has returned.
            if (!isDue(now) || (last.isRunning && (now.rules != null || isSettled || last.isOurs))) {
                return now
            }

            if (last.isRunning) {
                try {
                    last.settled.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return shared.state
                }
            } else {
                val load = Load(last.number + 1, isRefresh = false)
                if (shared.lastLoad.compareAndSet(last, load)) {
                    run(load)
                    return shared.state
                }
            }
        }
    }

    /**
     * What Android's main thread evaluates with: never the result of a request, and never a wait for one.
     *
     * Without rules in memory it reads the cache itself, so an app that starts has its saved rules from the first call.
     * It does so once for each load at most: before a load that it starts, or during or after one of another thread.
     */
    private fun onMainThread(): RulesState {
        while (true) {
            val last = shared.lastLoad.get()
            // Read before the state, as in loadIfDue().
            val isRunning = last.isRunning
            val now = shared.state
            if (isRunning || !isDue(now)) {
                if (now.rules == null && last.mainThreadReadsCache.compareAndSet(true, false)) {
                    serveSavedRules(last)
                }
                return shared.state
            }

            val load = Load(last.number + 1, isRefresh = false)
            if (shared.lastLoad.compareAndSet(last, load)) {
                loadInBackground(load)
                return shared.state
            }
        }
    }

    /** Runs a load on a thread of its own, unless the cache turns out to have rules that are still good. */
    private fun loadInBackground(load: Load) {
        var isStarted = false
        try {
            load.mainThreadReadsCache.set(false)
            if (shared.state.rules == null) {
                serveSavedRules(load)
            }
            if (isDue(shared.state)) {
                Thread({ runInBackground(load) }, "zenmanage-rules").apply { isDaemon = true }.start()
                isStarted = true
            }
        } finally {
            // Without a thread, because none is needed or there is no memory for one. The next call can try again.
            if (!isStarted) {
                load.end()
            }
        }
    }

    /**
     * Puts the rules in the cache in memory, if there are still none, however old they are.
     *
     * They are good for the rest of their TTL. A wait goes on as it was, though, and rules that a refresh failed to
     * replace stay due: the next load must ask the API.
     */
    private fun serveSavedRules(load: Load) {
        val saved = readCache(load) ?: return
        val rules = toRules(saved.response, saved.askedAt)
        val timeLeft = timeLeft(saved.askedAt)
        shared.addRules { now ->
            if (isDue(now) && !now.askApi && timeLeft > 0) stateFromNow(rules, timeLeft) else now.copy(rules = rules)
        }
    }

    @Suppress("TooGenericExceptionCaught") // Whatever the error is, only this thread sees it.
    private fun runInBackground(load: Load) {
        try {
            run(load)
        } catch (error: Error) {
            // No caller can get it, and on Android an error that nobody catches ends the app.
            logger.safely { error("Failed to load rules in the background: ${reason(error)}", error) }
        }
    }

    /**
     * Loads the rules from the API, with a request made after this was called.
     *
     * @throws Exception when that fails. The old rules then stay.
     */
    fun refresh() {
        if (surroundings.isMainThread()) {
            throw FetchRulesException(
                "refreshRules() can't load the rules on Android's main thread. Call it on another thread, such as on Dispatchers.IO"
            )
        }

        val lastWhenCalled = shared.lastLoad.get().number
        while (true) {
            val last = shared.lastLoad.get()
            if (last.isRunning) {
                awaitEnd(last)
            } else if (last.number > lastWhenCalled && last.answersRefresh) {
                last.throwError()
                return
            } else {
                val load = Load(last.number + 1, isRefresh = true)
                if (shared.lastLoad.compareAndSet(last, load)) {
                    run(load)
                    load.throwError()
                    return
                }
            }
        }
    }

    private fun awaitEnd(load: Load) {
        if (load.isOurs) {
            throw FetchRulesException(
                "refreshRules() can't be called by the cache or the logger while the rules are being loaded"
            )
        }
        try {
            load.ended.await()
        } catch (exception: InterruptedException) {
            Thread.currentThread().interrupt()
            throw FetchRulesException("Interrupted while waiting for the rules", exception)
        }
    }

    /**
     * Whether evaluations should load the rules, because their time or the wait after a failed load is over.
     *
     * That is so when either clock says it. The wall clock counts the time a device slept. If it was set, the rules are
     * due at once or no later than by [Surroundings.nanoTime]. Both times are taken anew with each load, so a clock
     * that was set costs one load at most.
     */
    private fun isDue(now: RulesState): Boolean {
        val goodFor = if (now.goodFor == RulesState.ONE_TTL) lifetime else now.goodFor
        if (surroundings.nanoTime() - now.sinceNanos >= goodFor) {
            return true
        }
        if (goodFor == FOREVER) {
            return false
        }
        val passed = surroundings.wallTime() - now.sinceMillis
        return passed >= TimeUnit.NANOSECONDS.toMillis(goodFor) || passed < -LONGEST_CLOCK_DIFFERENCE_MILLIS
    }

    private fun run(load: Load) {
        try {
            load.start()
            if (load.isRefresh) {
                logger.safely { info("Refreshing rules from API") }
            }
            load.replaces = shared.state
            if (load.isRefresh || shared.state.askApi || !useSavedRules(load)) {
                askApi(load)
            }
        } finally {
            load.end()
        }
    }

    /** Uses the rules in the cache, if they are newer than those in memory and still good. False if the API must be asked. */
    private fun useSavedRules(load: Load): Boolean {
        val saved = readCache(load)
        val timeLeft = if (saved == null) 0 else timeLeft(saved.askedAt)
        if (saved == null || timeLeft <= 0 || !isNewerSaved(saved, shared.state.rules)) {
            // The main thread can have put the same rules in memory since this load began. Then there is nothing to do.
            return !isDue(shared.state)
        }
        use(load, toRules(saved.response, saved.askedAt), timeLeft)
        return true
    }

    @Suppress("TooGenericExceptionCaught") // Whatever goes wrong, evaluations go on with the old rules or the defaults.
    private fun askApi(load: Load) {
        val askedAt = surroundings.wallTime()
        val entryBefore = shared.entryTime
        val response: RulesResponse
        val rules: LoadedRules
        try {
            response = apiClient.getRules()
            rules = toRules(response, askedAt)
        } catch (exception: Exception) {
            fail(load, exception)
            return
        }

        shared.replacedEntryTime = entryBefore
        use(load, rules, lifetime)
        load.isFromApi = true
        save(load, response, rules)
    }

    private fun fail(load: Load, error: Exception) {
        // An interrupt is meant for this caller, and says nothing about the API.
        load.isCutOff = error is InterruptedException || error.cause is InterruptedException
        if (load.isCutOff) {
            Thread.currentThread().interrupt()
            load.error = if (error is InterruptedException) FetchRulesException("Interrupted while fetching rules", error) else error
        } else {
            load.error = error
            keepOldRules(load, error)
        }
    }

    /**
     * Starts the wait after a load that failed, and logs it.
     *
     * The old rules can be the ones in the cache, even if they are past the TTL: when an app starts in an outage, or
     * when another process saved newer ones than this one has. When a refresh failed, an app that has rules keeps those.
     */
    private fun keepOldRules(load: Load, error: Exception) {
        var rules = shared.state.rules
        val askApi = shared.state.askApi || load.isRefresh
        if (rules == null || !askApi) {
            readCache(load)?.takeIf { isNewerSaved(it, rules) }?.let { rules = toRules(it.response, it.askedAt) }
        }

        settle(load, stateFromNow(rules, failedLoadWait, error, askApi))
        val served = if (shared.state.rules == null) "falling back to the configured defaults" else "keeping the old rules"
        logger.safely { warn("Failed to load rules, $served: ${reason(error)}") }
    }

    private fun use(load: Load, rules: LoadedRules, goodFor: Long) {
        settle(load, stateFromNow(rules, goodFor))
    }

    private fun stateFromNow(rules: LoadedRules?, goodFor: Long, error: Exception? = null, askApi: Boolean = false) =
        RulesState(rules, surroundings.nanoTime(), surroundings.wallTime(), goodFor, error, askApi)

    /** Replaces the state, unless it got newer rules since the load began. */
    private fun settle(load: Load, next: RulesState) {
        shared.replace(load.replaces, next)?.let { load.replaces = it }
        load.settled.countDown()
    }

    @Suppress("TooGenericExceptionCaught") // An app's own cache can throw anything.
    private fun save(load: Load, response: RulesResponse, rules: LoadedRules) {
        // Another process can have asked later and saved its rules already. Those stay, and are used here too.
        val saved = readCache(load)
        if (saved != null && isNewerSaved(saved, rules)) {
            val goodFor = if (cacheTtlSeconds > 0) timeLeft(saved.askedAt) else lifetime
            use(load, toRules(saved.response, saved.askedAt), goodFor)
            return
        }
        shared.replacedEntryTime = shared.entryTime

        try {
            val entry = objectMapper.valueToTree<ObjectNode>(response)
            val askedAt = rules.askedAt!! / MILLIS_PER_SECOND
            entry.put(ASKED_AT_FIELD, askedAt)
            val ttlSeconds = maxOf(cacheTtlSeconds, 0) + KEEP_EXPIRED_SECONDS
            cache.set(CACHE_KEY, objectMapper.writeValueAsString(entry), ttlSeconds)
            shared.entryTime = askedAt
        } catch (exception: Exception) {
            reportCacheFailure(load, "Failed to save the rules to the cache: ", exception)
        }
    }

    /** The rules in the cache, or null when it has none that can be read. */
    @Suppress("TooGenericExceptionCaught") // As in [save].
    private fun readCache(load: Load): SavedRules? {
        if (load.cacheFailed) {
            return null
        }

        val cached = try {
            cache.get(CACHE_KEY) ?: return null
        } catch (exception: Exception) {
            reportCacheFailure(load, "Failed to read the rules from the cache: ", exception)
            return null
        }

        return try {
            // Taken out, because an app's own ObjectMapper can refuse a field that RulesResponse doesn't have.
            val entry = objectMapper.readTree(cached) as? ObjectNode
            val stored = entry?.remove(ASKED_AT_FIELD)
            val response = entry?.let { objectMapper.treeToValue(it, RulesResponse::class.java) }
            if (response?.flags == null) {
                null
            } else {
                val entryTime = stored?.takeIf { it.isNumber }?.doubleValue()
                shared.entryTime = entryTime
                SavedRules(response, readTime(stored), entryTime)
            }
        } catch (exception: Exception) {
            reportCacheFailure(load, "Failed to parse cached rules: ", exception)
            null
        }
    }

    /** Whether saved rules are newer than others, and weren't replaced here. */
    private fun isNewerSaved(saved: SavedRules, others: LoadedRules?): Boolean {
        val wasReplaced = saved.entryTime != null && saved.entryTime == shared.replacedEntryTime
        return isNewer(saved.askedAt, others) && (others == null || !wasReplaced)
    }

    /**
     * When a cache entry says the API was asked, in milliseconds, or null when it doesn't say.
     *
     * A time that makes no sense counts as long ago. Two devices can differ by a little, but a time further ahead means
     * that a clock was set back, and the rules could seem new for years.
     */
    private fun readTime(stored: JsonNode?): Long? {
        if (stored == null || stored.isNull) {
            return null
        }
        val askedAt = if (stored.isNumber) Math.round(stored.doubleValue() * MILLIS_PER_SECOND) else 0
        return if (askedAt in 0..surroundings.wallTime() + LONGEST_CLOCK_DIFFERENCE_MILLIS) askedAt else 0
    }

    /**
     * What is left of the lifetime of rules from the cache, in nanoseconds.
     *
     * An entry that doesn't say how old it is counts as new: an app may have put it there. With a TTL of 0 or less, one
     * that does say has nothing left. It only serves an outage.
     */
    private fun timeLeft(askedAt: Long?): Long {
        if (askedAt == null) {
            return lifetime
        }
        val age = maxOf(0, surroundings.wallTime() - askedAt)
        return TimeUnit.MILLISECONDS.toNanos(TimeUnit.SECONDS.toMillis(cacheTtlSeconds.toLong()) - age)
    }

    /** The flags of the file and how it lists identifiers, in one. */
    private fun toRules(response: RulesResponse, askedAt: Long?): LoadedRules {
        val flags = response.flags.orEmpty().map(Flag::fromData)
        logUnreadableFlags(flags)

        val identifiers = IdentifierMatching.of(response.identifierHash)
        if (identifiers == IdentifierMatching.Unmatchable) {
            logger.safely {
                warn(
                    "The rules hash identifiers in a way this SDK version can't match, so no context or segment rule " +
                        "will match. Update the Zenmanage SDK."
                )
            }
        }

        return LoadedRules(flags, identifiers, askedAt)
    }

    private fun logUnreadableFlags(flags: List<Flag>) {
        flags.forEach { flag ->
            if (flag.type == FlagType.UNKNOWN) {
                logger.safely { warn("Flag '${flag.key}' can't be read; falling back to the caller's default value") }
            } else if (!hasContent(flag.rollout?.target) && !hasUsableValue(flag)) {
                logger.safely { warn("Flag '${flag.key}' has no usable value; falling back to the caller's default value") }
            }
        }
    }

    /** Logs trouble with the cache, once for each load. */
    private fun reportCacheFailure(load: Load, message: String, exception: Exception) {
        if (exception is InterruptedException) {
            Thread.currentThread().interrupt()
        } else if (!load.cacheFailed) {
            load.cacheFailed = true
            logger.safely { warn(message + reason(exception)) }
        }
    }

    /** A cache entry. Its [entryTime] is the time as it is there, and [askedAt] is 0 if that makes no sense. */
    private class SavedRules(val response: RulesResponse, val askedAt: Long?, val entryTime: Double?)

    internal companion object {
        /**
         * Older releases have keys of their own, because an app that goes back to one must not get what this release
         * saves. 3.1.0 and 3.1.1 (`zenmanage_rules_v2`) use an entry however old it is, and never load the rules again.
         * Those before them (`zenmanage_rules`) compare hashes of identifiers with raw ones. This release doesn't read
         * their keys either, so the first load after an upgrade asks the API.
         */
        const val CACHE_KEY: String = "zenmanage_rules_v3"

        /** The field of a cache entry with the time the API was asked for the rules, in Unix seconds. */
        const val ASKED_AT_FIELD: String = "zenmanage_asked_at"

        /** How long no evaluation asks for the rules after a load failed, or the TTL if that is shorter. */
        private const val FAILED_LOAD_WAIT_SECONDS: Long = 30

        /** How far the clocks of two processes that share a cache can be apart. */
        private const val LONGEST_CLOCK_DIFFERENCE_MILLIS: Long = FAILED_LOAD_WAIT_SECONDS * 1000

        /** How long past the TTL the cache keeps the rules, for an app that restarts while the API is down. */
        private const val KEEP_EXPIRED_SECONDS: Long = 30L * 24 * 60 * 60

        private const val MILLIS_PER_SECOND: Double = 1000.0
        private const val FOREVER: Long = Long.MAX_VALUE

        /** What went wrong, with the cause if the message doesn't have it already. */
        fun reason(error: Throwable): String {
            val message = messageOf(error)
            val cause = error.cause?.let(::messageOf) ?: return message
            return if (message.contains(cause)) message else "$message: $cause"
        }

        private fun messageOf(error: Throwable): String =
            error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
    }
}

/** Whether rules that the API was asked for at this time are newer than others. */
private fun isNewer(askedAt: Long?, others: LoadedRules?): Boolean =
    others == null || (askedAt != null && (others.askedAt == null || askedAt > others.askedAt))

/**
 * What evaluations go by. It is replaced as a whole, so they read it without a lock.
 *
 * @property rules null when there are none
 * @property sinceNanos when the rules were loaded, or the last load failed, by [Surroundings.nanoTime]
 * @property sinceMillis the same moment by [Surroundings.wallTime]
 * @property goodFor for how many nanoseconds after that evaluations don't load the rules, or [ONE_TTL]
 * @property error why the last load failed, or null if it didn't
 * @property askApi keeps the next load away from the cache. A failed refresh sets it, since the cache still has the
 *     rules that the refresh was to replace, and a load from the API clears it.
 */
internal data class RulesState(
    val rules: LoadedRules?,
    val sinceNanos: Long,
    val sinceMillis: Long,
    val goodFor: Long,
    val error: Exception? = null,
    val askApi: Boolean = false
) {
    /** Whether an app set these flags. A load makes a state of its own. */
    val isSetByApp: Boolean get() = goodFor == ONE_TTL

    /**
     * What this becomes if it was to replace [other], which appeared during the load, or null if that has to stay.
     *
     * Flags that an app set stay. Saved rules that the main thread found go, unless they are newer: another process can
     * have saved them since. A failed load has none to put in their place, so it keeps them and starts its wait.
     */
    fun over(other: RulesState): RulesState? = when {
        other.isSetByApp -> null
        other.rules == null || !isNewer(other.rules.askedAt, rules) -> this
        error != null -> copy(rules = other.rules)
        else -> null
    }

    companion object {
        /** For flags that an app sets: only the manager that uses them knows its TTL. */
        const val ONE_TTL: Long = -1
    }
}

/** One load. The thread that runs it writes the fields, and others read them after it has ended. */
internal class Load(val number: Long, val isRefresh: Boolean) {
    @Volatile
    private var thread: Thread? = null

    /** Reached when the load has replaced the state. Evaluations don't wait until the rules are saved. */
    val settled = CountDownLatch(1)
    val ended = CountDownLatch(1)

    /** The state this load may replace. */
    var replaces: RulesState? = null
    var isFromApi: Boolean = false
    var isCutOff: Boolean = false
    var error: Exception? = null

    @Volatile
    var cacheFailed: Boolean = false

    /** Whether the main thread may still read the cache on account of this load. */
    val mainThreadReadsCache = AtomicBoolean(true)

    val isSettled: Boolean get() = settled.count == 0L
    val isRunning: Boolean get() = ended.count > 0L
    val isOurs: Boolean get() = Thread.currentThread() === thread

    /** Whether a refresh that waited for this load has its result. */
    val answersRefresh: Boolean get() = isFromApi || (isRefresh && error != null && !isCutOff)

    fun throwError() {
        error?.let { throw it }
    }

    fun start() {
        thread = Thread.currentThread()
    }

    fun end() {
        thread = null
        // In this order: a load that is settled and still running has replaced the state.
        ended.countDown()
        settled.countDown()
    }
}
