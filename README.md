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

Rules load over the network on the thread that first reads a flag, so on Android read flags off the main thread, such as on `Dispatchers.IO`.

## Installation

The SDK is published to [Maven Central](https://central.sonatype.com/artifact/com.zenmanage/zenmanage-kotlin).

### Gradle (Kotlin DSL)

```kotlin
dependencies {
    implementation("com.zenmanage:zenmanage-kotlin:3.1.0")
}
```

### Gradle (Groovy)

```groovy
dependencies {
    implementation 'com.zenmanage:zenmanage-kotlin:3.1.0'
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

### Hashed identifiers

The rules file can list the identifiers of your context and segment rules as hashes, so that it doesn't list who you target in plain text. When it does, the SDK hashes your context's identifier the same way (SHA-256 of the file's salt and the identifier) before comparing. Your code doesn't change, and percentage rollouts still use the identifier as you set it. A file that hashes identifiers in a way the SDK doesn't know matches no context or segment rule, and the SDK logs a warning. This is not encryption: someone who already knows or can guess an identifier can still check whether it is listed.

The rules are cached under the key `zenmanage_rules_v2`. If your own code reads, writes or deletes the cached rules by name, use that key.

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
