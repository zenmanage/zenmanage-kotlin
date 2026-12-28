package com.zenmanage.kotlin.cache

/** Far enough away to mean never, and near enough to be added to the time without an overflow. */
private const val LONGEST_TTL_SECONDS: Long = Long.MAX_VALUE / 2000

/** When an entry that is written at [now] expires. Both are Unix times in milliseconds. */
internal fun expiresAt(now: Long, ttlSeconds: Long): Long =
    now + ttlSeconds.coerceIn(-LONGEST_TTL_SECONDS, LONGEST_TTL_SECONDS) * 1000L
