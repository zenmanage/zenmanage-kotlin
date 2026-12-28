package com.zenmanage.kotlin.cache

import android.content.SharedPreferences
import kotlin.math.max

public class SharedPreferencesCache internal constructor(
    private val sharedPreferences: SharedPreferences,
    private val namespace: String,
    private val now: () -> Long
) : Cache {
    public constructor(sharedPreferences: SharedPreferences, namespace: String = "zenmanage") :
        this(sharedPreferences, namespace, System::currentTimeMillis)

    /**
     * An entry that has expired stays until the next [set] replaces it. Removing it here would write the whole
     * preferences file, as this process last read it, over what another process or thread may have just saved.
     */
    override fun get(key: String): String? {
        val expiry = sharedPreferences.getLong(expiryKey(key), 0L)
        return if (expiry <= 0L || expiry < now()) null else sharedPreferences.getString(valueKey(key), null)
    }

    override fun set(key: String, value: String, ttlSeconds: Long): Unit {
        sharedPreferences.edit()
            .putString(valueKey(key), value)
            .putLong(expiryKey(key), expiresAt(now(), max(ttlSeconds, 1L)))
            .apply()
    }

    override fun has(key: String): Boolean = get(key) != null

    override fun delete(key: String): Unit {
        sharedPreferences.edit()
            .remove(valueKey(key))
            .remove(expiryKey(key))
            .apply()
    }

    override fun clear(): Unit {
        val keys = sharedPreferences.all.keys.filter { it.startsWith("$namespace:") }
        val editor = sharedPreferences.edit()
        keys.forEach(editor::remove)
        editor.apply()
    }

    private fun valueKey(key: String): String = "$namespace:$key:value"

    private fun expiryKey(key: String): String = "$namespace:$key:expires"
}
