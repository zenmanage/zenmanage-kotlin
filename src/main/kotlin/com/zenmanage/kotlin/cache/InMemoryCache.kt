package com.zenmanage.kotlin.cache

import java.util.concurrent.ConcurrentHashMap

public class InMemoryCache internal constructor(private val now: () -> Long) : Cache {
    public constructor() : this(System::currentTimeMillis)

    private data class CacheItem(val value: String, val expiresAtEpochMillis: Long)

    private val storage: ConcurrentHashMap<String, CacheItem> = ConcurrentHashMap()

    override fun get(key: String): String? {
        val item = storage[key] ?: return null
        if (item.expiresAtEpochMillis < now()) {
            // Not a value that another thread has just set.
            storage.remove(key, item)
            return null
        }
        return item.value
    }

    override fun set(key: String, value: String, ttlSeconds: Long): Unit {
        storage[key] = CacheItem(value, expiresAt(now(), ttlSeconds))
    }

    override fun has(key: String): Boolean = get(key) != null

    override fun delete(key: String): Unit {
        storage.remove(key)
    }

    override fun clear(): Unit {
        storage.clear()
    }
}
