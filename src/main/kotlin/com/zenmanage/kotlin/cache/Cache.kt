package com.zenmanage.kotlin.cache

/**
 * Where the SDK keeps the rules between loads, and for the next start of the app.
 *
 * The SDK keeps the rules for 30 days longer than the configured cache TTL, for an app that restarts while the API can't
 * be reached, and [set] gets that longer time. A cache doesn't have to check how old the rules are, because the entry
 * says when they were requested.
 *
 * If a cache throws, the SDK logs a warning and goes on without it.
 */
public interface Cache {
    public fun get(key: String): String?

    public fun set(key: String, value: String, ttlSeconds: Long)

    public fun has(key: String): Boolean

    public fun delete(key: String)

    public fun clear()
}
