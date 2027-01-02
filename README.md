# Zenmanage Kotlin SDK

[![CI](https://github.com/zenmanage/zenmanage-kotlin/actions/workflows/ci.yml/badge.svg)](https://github.com/zenmanage/zenmanage-kotlin/actions/workflows/ci.yml) [![Version](https://img.shields.io/github/v/release/zenmanage/zenmanage-kotlin)](https://github.com/zenmanage/zenmanage-kotlin/releases) [![License](https://img.shields.io/github/license/zenmanage/zenmanage-kotlin)](LICENSE) [![Codacy Badge](https://app.codacy.com/project/badge/Grade/4af208ad91c64af6b559eb3ea4d52126)](https://app.codacy.com/gh/zenmanage/zenmanage-kotlin/dashboard?utm_source=gh&utm_medium=referral&utm_content=&utm_campaign=Badge_grade)

Add feature flags to your Kotlin and Android applications in minutes. Control feature rollouts, run A/B tests, and manage runtime configuration without redeploying.

## Why Zenmanage?

- Fast evaluations with local caching
- Context-aware targeting for users and organizations
- Deterministic percentage rollouts (CRC32 bucketing)
- Graceful defaults and fail-safe behavior
- Built for Kotlin-first and Java interop use cases

## Requirements

- JDK 11+
- Kotlin 2.2+
- Android apps: API level 26+ (Android 8.0), with the `INTERNET` permission

On Android, make the first read off the main thread, such as on `Dispatchers.IO`. That call downloads the rules and waits for them. The main thread never waits: a read there uses the rules that an earlier launch saved, or gets your default until the rules are loaded. See [Android's main thread](#androids-main-thread).

## Installation

The SDK is published to [Maven Central](https://central.sonatype.com/artifact/com.zenmanage/zenmanage-kotlin).

### Gradle (Kotlin DSL)

```kotlin
dependencies {
    implementation("com.zenmanage:zenmanage-kotlin:3.2.0")
}
```

### Gradle (Groovy)

```groovy
dependencies {
    implementation 'com.zenmanage:zenmanage-kotlin:3.2.0'
}
```

## Get Started

```kotlin
import com.zenmanage.kotlin.Zenmanage
import com.zenmanage.kotlin.config.ConfigBuilder

val config = ConfigBuilder.create()
    .withEnvironmentToken("mob_your_mobile_key_here")
    .build()

val zenmanage = Zenmanage(config)

val enabled = zenmanage.flags()
    .single("new-dashboard", false)
    .isEnabled()
```

## Key Compatibility

- Supported token prefixes: `srv_` and `mob_`
- Rejected token prefix: `cli_`

## Common Use Cases

### Context-Based Evaluation

```kotlin
import com.zenmanage.kotlin.context.Attribute
import com.zenmanage.kotlin.context.Context

val context = Context.single("user", "user-123", "Alice")
    .addAttribute(Attribute("country", listOf("US")))

val premiumEnabled = zenmanage.flags()
    .withContext(context)
    .single("premium-feature", false)
    .isEnabled()
```

### Defaults Collection

```kotlin
import com.zenmanage.kotlin.flags.DefaultsCollection

val defaults = DefaultsCollection.fromMap(
    mapOf(
        "new-ui" to true,
        "api-version" to "v2",
        "max-items" to 100
    )
)

val version = zenmanage.flags()
    .withDefaults(defaults)
    .single("api-version")
    .asString()
```

### JSON Flags

```kotlin
val config = zenmanage.flags()
    .single("checkout-config", mapOf("maxItems" to 10, "theme" to "dark"))
    .asJson()
```

`asJson()` decodes both JSON objects (as `Map<String, Any?>`) and JSON arrays (as `List<Any?>`).

### Flags the SDK can't read

A flag the SDK can't read, such as one with no published value or a type added after your SDK release, is treated as missing: `single()` serves your default and `all()` leaves it out. The other flags are served as usual, and the skipped flag's key is logged as a warning. Pass a default to `single()`, or set a `DefaultsCollection`, because a missing flag with no default throws `EvaluationException`.

### Percentage Rollouts

```kotlin
import com.zenmanage.kotlin.context.Context

val context = Context.single("user", "user-42")

val inRollout = zenmanage.flags()
    .withContext(context)
    .single("new-checkout-flow", false)
    .isEnabled()
```

## Value Types & Cross-Type Coercion

A flag's `type` is one of `boolean`, `string`, `number`, or `json`. Each type has a matching accessor (`asBool()`, `asString()`, `asNumber()`, `asJson()`), plus `isEnabled()` for boolean flags specifically.

`asJson()` returns the decoded value: a JSON object decodes to `Map<String, Any?>`, a JSON array decodes to `List<Any?>`.

Every accessor recognizes its own flag type and never converts between types. Called on any other type, it returns a safe value instead:

| Flag type ↓ \ Called on → | `asBool()` | `asString()` | `asNumber()` | `asJson()` |
|---|---|---|---|---|
| `boolean` | the value | `""` | `0` | `emptyMap()` |
| `string` | `true` | the string | `0` | `emptyMap()` |
| `number` | `true` | `""` | the number | `emptyMap()` |
| `json` | `true` | `""` | `0` | the decoded map/list |

`asBool()` returns `true` for every non-boolean flag, whatever its value, including a `number` flag set to `0` or a `string` flag set to `""`. Use `isEnabled()` when you mean "is this boolean flag on": it returns `false` for any non-boolean flag.

A `json` flag whose decoded value isn't itself an object or array (a bare JSON scalar such as `5` or `"x"`, which the API allows but which real flags won't normally use) makes `asJson()` return `emptyMap()` too, rather than wrapping the scalar or throwing.

**Default values** passed to `single(key, default)` or `DefaultsCollection` are typed from the Kotlin value itself: a `Map` or `List` default becomes a `json`-typed flag (not a stringified fallback), so `asJson()` on a missing flag with a `Map`/`List` default returns that value unchanged.

## Usage reporting

Usage reports show you which flags your code still uses. They are sent in the background, and never delay or fail an evaluation.

- `single()` reports the flag each time you call it.
- `all()` reports nothing itself. Each flag it returns reports once, the first time you read its value with `isEnabled()`, `getValue()` or one of the `as` functions. Reading a key or a type, or writing the flags as JSON with Jackson, reports nothing. A flag you make with `copy()` never reports.

Turn reporting off with `withUsageReporting(false)`.

## Loading the rules

The first evaluation loads the rules, and the first one after the cache TTL loads them again. The TTL is an hour unless you set it with `withCacheTtlSeconds()`. It goes on while a device sleeps. Rules that come from the cache are used for the rest of their TTL.

The call that loads the rules waits for them. During a reload, all other calls use the old rules and don't wait. There is never more than one load at a time.

A manager and every copy made from it with `withContext()` or `withDefaults()` share the rules, so one load or refresh serves them all.

`refreshRules()` always asks the API, with a request made after you called it. If a load is in progress, it waits for that one first. Calls that wait at the same time share one request.

```kotlin
zenmanage.flags().refreshRules()
```

### Android's main thread

`single()` and `all()` never use the network on the main thread, and never wait for a load there. If the rules are due, the call starts the load on a background thread and returns at once with the old rules, or with your defaults if there are none yet.

A cold launch can read flags on the main thread from the first call, if the app has a cache that survives a restart, such as `SharedPreferencesCache`. With no rules in memory, the call reads the cache:

- Rules within the cache TTL are used for the rest of it, and nothing is loaded.
- Older rules, up to 30 days past the TTL, are used at once, and a background thread loads new ones.
- Without saved rules you get your defaults, and a background thread loads the rules.

It reads the cache once for each load at most, and never writes it. On the very first launch there is nothing saved yet, so read a flag once on another thread before the first screen needs one:

```kotlin
lifecycleScope.launch {
    withContext(Dispatchers.IO) { zenmanage.flags().all() }
    // From here on, reads on the main thread get your flags.
}
```

`refreshRules()` throws `FetchRulesException` on the main thread. Call it on another one.

### When the API can't be reached

- Flags keep the values they had. If there are no rules yet, `single()` serves your default and `all()` returns the entries of your `DefaultsCollection`, or an empty list without one. Only `single()` for a flag with no default throws `EvaluationException`, as it does for any missing flag. Its message says why the rules failed to load, and `cause` is that error.
- After a failed load, no evaluation asks the API again for 30 seconds, or for the cache TTL if that is shorter. `refreshRules()` doesn't wait. If it fails it throws `FetchRulesException`, your flags keep the rules they had, and the 30 seconds start again.
- Each failed load logs one warning to your `Logger`. It gives the reason, and says if the old rules or your defaults are served. Each of its attempts also logs `Failed to fetch rules`.
- An app that restarts uses the rules it last saved, also if they are older than the cache TTL. The API is still asked first. This needs a cache that survives a restart, such as `filesystem` or `SharedPreferencesCache`. The default `memory` cache is empty after a restart.
- The call that tries again waits for the result, unless it is on Android's main thread. If the API accepts connections but never answers, that takes about 30 seconds: three tries of 10 seconds.

### Interrupts and coroutines

A load runs on the thread of the call that needs it. If that thread is interrupted, as `runInterruptible` does when its coroutine is cancelled, `single()` and `all()` return with the old rules or your defaults, and `refreshRules()` throws `FetchRulesException`. A thread that waits for another one's load stops waiting at once. One that is making a request itself finishes that request first, and keeps the rules if it was the last one it needed. The thread's interrupt flag stays set.

An interrupt is not a failed load: it logs no warning and starts no wait, and the next call, or one that was waiting, loads the rules.

## Caching

### Memory cache (default)

```kotlin
ConfigBuilder.create()
    .withEnvironmentToken("mob_your_mobile_key_here")
    .withCacheBackend("memory")
    .build()
```

### Filesystem cache

On Android, use a directory inside your app, such as `File(context.cacheDir, "zenmanage").absolutePath`.

```kotlin
ConfigBuilder.create()
    .withEnvironmentToken("srv_your_server_key_here")
    .withCacheBackend("filesystem")
    .withCacheDirectory("/tmp/zenmanage-cache")
    .build()
```

### Android SharedPreferences cache

```kotlin
import android.content.Context
import com.zenmanage.kotlin.cache.SharedPreferencesCache

fun createZenmanage(appContext: Context): Zenmanage {
    val prefs = appContext.getSharedPreferences("zenmanage", Context.MODE_PRIVATE)

    val config = ConfigBuilder.create()
        .withEnvironmentToken("mob_your_mobile_key_here")
        .withCache(SharedPreferencesCache(prefs))
        .build()

    return Zenmanage(config)
}
```

### What the cache keeps

The cache keeps the rules for 30 days past the TTL, for a restart while the API can't be reached. A custom `Cache` gets that longer time as the `ttlSeconds` of `set()`. It doesn't have to check how old the rules are, because the entry says when the API was asked for them, in the field `zenmanage_asked_at`. An entry without that field, such as one you put there yourself, counts as new.

**Memcached reads a lifetime of more than 30 days as a date**, and the entry is gone at once. If your cache calls Memcached, pass it the current Unix time plus `ttlSeconds`.

The rules are cached under the key `zenmanage_rules_v3`. If your own code reads, writes or deletes the cached rules by name, use that key. Versions 3.1.0 and 3.1.1 used `zenmanage_rules_v2`, and those before them `zenmanage_rules`. The SDK doesn't read the old keys, so the first load after upgrading fetches the rules once. An app that goes back to an older version doesn't read the new key, so it never gets rules that were kept past the TTL.

Several processes can share a `filesystem` cache directory. A slow load in one of them never puts older rules back over newer ones that another has saved. `SharedPreferences` don't support more than one process.

A cache that throws doesn't break an evaluation. The SDK logs a warning and goes on without it. A cache or `Logger` that evaluates a flag while the rules are being loaded gets the old rules, or your default. If it calls `refreshRules()` then, that throws.

### Hashed identifiers

The rules file can list the identifiers of your context and segment rules as hashes, so that it doesn't list who you target in plain text. When it does, the SDK hashes your context's identifier the same way (SHA-256 of the file's salt and the identifier) before comparing. Your code doesn't change, and percentage rollouts still use the identifier as you set it. A file that hashes identifiers in a way the SDK doesn't know matches no context or segment rule, and the SDK logs a warning. This is not encryption: someone who already knows or can guess an identifier can still check whether it is listed.

## Java Interop

The API is intentionally Java-friendly:

- Non-suspending, synchronous flag evaluation
- Builder-based configuration
- Nullable-safe default handling

## Examples

See [examples/README.md](examples/README.md) for the full sample set:

- simple_flags.kt
- context_based_flags.kt
- defaults.kt
- caching.kt
- ab_testing.kt
- percentage_rollouts.kt
- android-app/ (standalone Android integration sample)

## Quality and Coverage

Run tests and coverage report:

```bash
./gradlew clean test jacocoTestReport jacocoTestCoverageVerification
```

Coverage report output:

- `build/reports/jacoco/test/html/index.html`
