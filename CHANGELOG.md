# Changelog

All notable changes to this project will be documented in this file.

## [Unreleased]

### Changed

- A flag from `all()` reports usage the first time its value is read, with the context and default from when `all()` was called. Before, flags read through `all()` were never reported. Calling `all()` still reports nothing, and neither does writing its flags as JSON with Jackson. Code that reads the value of every flag marks every flag as used.

### Fixed

- Old saved rules no longer replace newer ones in memory when the clock was set back and saving the newer ones failed. Before, that could still happen at a later load. (ZEN-2792)

## [3.2.0] - 2026-12-28

### Changed

- The rules are loaded again after the cache TTL, which is an hour unless you set it. Before, a manager that had loaded its rules kept them until you called `refreshRules()` or restarted the app. The first call after the TTL waits for the new rules, and other calls use the old ones in the meantime.
- On Android's main thread, `single()` and `all()` no longer use the network, and never wait for a load. If the rules are due, the call starts the load on a background thread and returns the old values, or your defaults if there are no rules yet. A cold launch still reads the rules that an earlier one saved. If they are older than the cache TTL, they are now used while the background thread loads new ones.
- `refreshRules()` on Android's main thread throws at once, also in an app that lets its main thread use the network.
- `all()` no longer throws when the rules can't be loaded. It returns the entries of your `DefaultsCollection`, typed as `single()` serves them, or an empty list if you have none. If you relied on that exception to notice an outage, call `refreshRules()`, which still throws it. When there are rules, `all()` never adds defaults to them.
- The cache keeps the rules for 30 days past the cache TTL. A custom `Cache` now gets that longer time as the `ttlSeconds` of `set()`. **If yours calls Memcached, pass it the current Unix time plus `ttlSeconds`**, because Memcached reads more than 30 days as a date and drops the entry at once.
- The rules are cached under a new key, `zenmanage_rules_v3`. The first load after upgrading fetches the rules once. An app that goes back to 3.1.1 doesn't read the new key, so it never gets rules that were kept past the TTL, which that release would use without loading them again. If your own code reads, writes or deletes the cached rules by name, use the new key.
- When the rules can't be loaded, the `EvaluationException` that `single()` throws for a flag without a default says why in its message, and its `cause` is the load error.
- The `filesystem` cache and `SharedPreferencesCache` no longer delete an entry that has expired when they read it. The next save replaces it.
- Flags set through `FlagManager.SharedState.flags` are used for one cache TTL. After that the rules are loaded again.

### Fixed

- An outage of the API no longer makes every `single()` and `all()` ask it again, up to three times, and wait for it. After a failed load, evaluations wait 30 seconds before they ask again, or the cache TTL if that is shorter. Until then they use the old rules, or your defaults if there are none. `refreshRules()` doesn't wait.
- An app that restarts while the API is down now uses the rules it last saved, also when they are older than the cache TTL. Before, it got your defaults. The API is still asked first, and the saved rules are used only when that fails. This needs a cache that survives a restart, such as `filesystem` or `SharedPreferencesCache`.
- A manager and its copies share one load. Before, each could make its own at the same time, and calls that already had rules had to wait for it. A refresh waits for a load in progress before it makes its own request.
- A failed load logs one warning, not one for every evaluation. It says why the load failed, and if the old rules or your defaults are served. Each attempt still logs `Failed to fetch rules`.
- An interrupted thread no longer counts as a failed load. Its interrupt flag stays set, and another thread that was waiting loads the rules.
- A slow load no longer puts older rules back in the cache after another process has saved newer ones.
- A cache that throws no longer costs you the rules. The SDK logs a warning and goes on without the cache. A logger that throws no longer breaks an evaluation either.
- A process that reads the `filesystem` cache while another one writes it no longer gets half a file, and a full disk no longer costs the value that was there.

## [3.1.1] - 2026-12-27

### Changed

- Updated Jackson (`jackson-databind` and `jackson-module-kotlin`) from 2.23.0 to 2.23.1. Both are `api` dependencies, so apps pick up the new version transitively. No SDK API changes.
- Updated the `gradle/actions/setup-gradle` action (6.4.1 to 6.5.0) that CI and publishing use.

## [3.1.0] - 2026-12-20

### Added

- The SDK can evaluate rules files that list identifiers as hashes. The API is starting to hash the identifiers of context and segment rules, so that the rules file no longer lists who you target in plain text. This is not encryption: someone who already knows or can guess an identifier can still check whether it is listed. When a file says its identifiers are hashed, the SDK hashes your context's identifier the same way (SHA-256 of the file's salt and the identifier) before comparing. Your code doesn't change, and percentage rollouts still use the identifier as you set it. A file that hashes identifiers in a way this version doesn't know matches no context or segment rule, and the SDK logs a warning. It works the same on the JVM and on Android.
- `RulesResponse.identifierHash` holds the marker a rules file carries when it hashes identifiers.

### Changed

- Rules are now cached under the key `zenmanage_rules_v2` (before, `zenmanage_rules`), so that an older version of the SDK never reads hashed rules after a downgrade. The first load after you upgrade fetches the rules from the API. If your own code reads, writes or deletes the cached rules by name, use the new key.

### Fixed

- A flag with a base value and an active rollout that has no value of its own now serves the base value to people inside the rollout. Before, the flag read as missing for them, so `single()` served your default and `all()` left it out. A rollout with no value of its own is ignored, rules and all, as in the Java and JavaScript SDKs. A rollout whose value this release can't read still makes the flag missing for the people it serves.

## [3.0.2] - 2026-12-14

### Fixed

- One flag the SDK can't read, such as a flag with no `type`, no `target` or a `target` of `[]`, no longer makes the whole rules file fail to load or gets served as an empty value. That flag is treated as missing (`single()` serves your default and `all()` leaves it out), every other flag still evaluates, and a cached rules file is kept. The skipped flag's key is logged as a warning. A missing flag with no default still throws `EvaluationException`.
- A rollout percentage outside 0 to 100 no longer makes `single()` and `all()` throw. Below 0 includes nobody, and above 100 includes everyone with an identifier. `RolloutBucketer.isInBucket()` no longer throws for such a percentage either.

## [3.0.1] - 2026-12-13

### Fixed

- A rules request that answers 401, 403 or 404 is no longer retried. The SDK made 3 requests; it now makes one, then serves your defaults. 429, 5xx and network errors still get 3 attempts.
- `FetchRulesException.statusCode` now holds the HTTP status of the last attempt. It was `null` on the exception `getRules()` threw.

## [3.0.0] - 2026-12-11

### Changed

- **Breaking: the SDK needs Kotlin 2.2 or later.** It is built with Kotlin 2.5.0, which can't compile below language level 2.2, so the SDK now emits Kotlin 2.2 metadata. An app on Kotlin 2.0 or 2.1 can no longer compile against it. To upgrade, move the app to Kotlin 2.2 or later, or stay on 2.0.0. The SDK asks for `kotlin-stdlib` 2.2.21, and CI compiles and runs an app on Kotlin 2.2.0.
- Updated Kotlin from 2.4.21 to 2.5.0, in the SDK and in `examples/android-app`.

## [2.0.0] - 2026-12-04

### Changed

- **Breaking: `asString()` and `asNumber()` no longer convert between flag types.** Called on a flag of another type, they now return `""` and `0.0`, the same safe values `asJson()` already returned (`emptyMap()`). This matches the cross-SDK coercion table and the README. Calls on a flag of the matching type are unchanged.

  | Flag value | Call | Before | Now |
  | -- | -- | -- | -- |
  | `true` | `asString()` | `"true"` | `""` |
  | `42` | `asString()` | `"42.0"` | `""` |
  | `true` | `asNumber()` | `1.0` | `0.0` |
  | `"42"` | `asNumber()` | `42.0` | `0.0` |

  To upgrade, call the accessor that matches the flag's type: `asString()` for `string` flags, `asNumber()` for `number` flags, `isEnabled()` for `boolean` flags. If you relied on the conversion, convert it yourself, for example `flag.asNumber().toString()`.
- Updated Jackson (`jackson-databind` and `jackson-module-kotlin`) from 2.19.4 to 2.23.0. Both are `api` dependencies, so apps pick up the new version transitively. Android still needs API 26 or later, and an app with a lower `minSdk` can no longer build with the SDK.
- Updated the Gradle wrapper to 9.9.3.

### Fixed

- Apps on Kotlin 2.0, 2.1 and 2.2 can compile against the SDK, as the README says. Releases 1.0.2 to 1.2.0 asked for `kotlin-stdlib` 2.4.21, which those compilers can't read. The SDK now asks for 2.0.21, and Jackson raises that to 2.1.21. CI compiles and runs an app on Kotlin 2.0.0.
- `context` rules: `notequal` and `notin` are now the exact opposite of `equal` and `in`, so they also match when none of the rule's targets applies to the context's type. For example, "not in user `alice`" now matches an organization, which can change which rule that context matches. A context without an identifier, and a rule without targets, still match nothing.
- The README described an older `asBool()` that coerced the underlying value. The coercion section now lists `asBool()` in the table and says it returns `true` for every non-boolean flag.
- Releases now publish to Maven Central automatically. Before, each one was uploaded and then waited for a manual step, so a version could be released on GitHub and still be missing from Maven Central.

## [1.2.0] - 2026-11-29

### Changed

- **Android now needs API 26 (Android 8.0) or later.** Earlier releases listed API 21, but the SDK could not start on any Android version, and the Jackson release it depends on needs API 26 to run.
- `ApiClient` no longer takes a `java.net.http.HttpClient` constructor argument. Code that passed one has to drop it, and code that constructs or subclasses `ApiClient` has to be recompiled.
- Requests use HTTP/1.1. The 10 second (rules) and 5 second (usage) timeouts now apply to connecting and to each wait for data, instead of to the wait for the response to start.
- Usage reports are sent from a pool of eight background threads. If 10,000 are already waiting, new ones are dropped.
- CI runs the SDK on Android emulators at API 26 and 35.

### Fixed

- The SDK now runs on Android. Creating a `Zenmanage` instance failed with `NoClassDefFoundError` because the API client used `java.net.http`, which Android doesn't have. Requests now go through `HttpURLConnection`.
- The filesystem cache now works on Android. It called `Path.of`, `Files.readString` and `Files.writeString`, which Android only added in much later releases.
- Usage reports now keep context and default values written in non-Latin scripts. A value such as `日本` used to leave the context out of the report. Non-ASCII characters are now sent as JSON escapes.

## [1.1.2] - 2026-11-29

### Fixed

- `segment` rules now count every member of the segment. `equal` matched only the first member, and `notequal` matched every other member of the segment. `notequal` and `notin` now also match when the segment is empty or has no member of the context's type. A rule whose member list is missing or can't be read matches nothing. `context` rules are unchanged.

## [1.1.1] - 2026-11-23

### Fixed

- Android apps with `minSdk` below 26 failed to build with 1.0.2 and 1.1.0 ("MethodHandle.invoke and MethodHandle.invokeExact are only supported starting with Android O"). `jackson-module-kotlin` 2.20 and newer use `MethodHandle`, which Android only dexes from API 26. Jackson goes back to 2.19.4 (`jackson-databind` and `jackson-module-kotlin`), which dexes down to API 21 as the README promises. Dependabot now skips Jackson minor and major updates until one is verified at API 21.

### Changed

- The Android example app builds at `minSdk = 21`, the lowest API level the README promises, so CI catches a dependency that raises it. The example is now a plain Activity: it no longer uses AndroidX AppCompat, Material Components or core-ktx, which all require API 23.
- CI now builds the Android example app (`examples/android-app`) on every pull request, so Dependabot bumps to its plugins are verified. No SDK behavior changes.

## [1.1.0] - 2026-11-21

### Changed

- Upgraded Jackson from 2.22.4 to 2.23.0 (`jackson-databind` and `jackson-module-kotlin`). Both are `api` dependencies, so apps pick up the new version transitively.
- Upgraded JUnit Jupiter from 5.11.1 to 6.1.3 for the test suite, which now compiles for Java 17. The published artifact still targets Java 11.
- Pinned GitHub Actions to commit SHAs. No SDK behavior changes.

## [1.0.2] - 2026-10-30

### Changed
- Upgraded Jackson from 2.18.0 to 2.22.4 (`jackson-databind` and `jackson-module-kotlin`). Both are `api` dependencies, so apps pick up the new version transitively.
- Upgraded the Kotlin Gradle plugin from 2.2.21 to 2.4.21. `apiVersion` and `languageVersion` stay at 2.0, so Kotlin 2.0+ consumers can still read the published metadata.

## [1.0.1] - 2026-10-28

- Publishing: the release workflow uploads to Maven Central on each GitHub Release. The in-repo publishing checklist was removed.

## [1.0.0] - 2026-10-25

First stable release. From 1.0.0 on, the public API follows semantic versioning.

- Added `ZenmanageSDK.VERSION`, the single source for the SDK version. It is sent to the API as `X-ZEN-CLIENT-AGENT: zenmanage-kotlin/<version>` on every request, including the CDN rules fetch. Previously the default was hard-coded to `0.1.0`.
- Rules are now evaluated lowest `position` first, regardless of the order they arrive in the payload, matching the Swift, PHP, Ruby, and Flutter SDKs. Rules without a `position` count as `0`, and rules that share a position keep their payload order.
- An out-of-range rollout percentage now throws `EvaluationException` (a `ZenmanageException`) instead of `IllegalArgumentException`, so callers can catch every SDK error with one type.
- The artifact is compiled to Java 11 bytecode. Earlier builds targeted JDK 21 and would not load on JDK 11 through 20 runtimes or on Android.
- Publishing moved from the retired Sonatype OSSRH to the Maven Central Portal.
- Fixed `Flag.asBool()` returning `false` instead of `true` for non-boolean-typed flags in some cases — most notably `json`-typed flags (which had no fallback branch at all), but also `string`/`number`-typed flags whose value didn't happen to parse as a boolean literal or a nonzero number. Per the documented cross-type coercion contract, `asBool()` now always returns `true` for any non-boolean-typed flag, regardless of the underlying value.
- Fixed `FlagManager.single()` throwing when the rules fetch itself failed (e.g. an unreachable/invalid environment key), even when the caller supplied an inline default or a `DefaultsCollection` entry. `single()` now falls back to serving that default instead, matching the reference PHP SDK's `loadFlagsOrFallBackToDefaults()` pattern.

## [0.2.0] - 2026-09-25

- Added `Flag.asJson(): Any` — the SDK now supports the `json` flag type, exposing structured (object/array) flag values alongside the existing `asBool()`/`asString()`/`asNumber()` accessors. A JSON object decodes to `Map<String, Any?>`, a JSON array decodes to `List<Any?>`.
- `Map`/`List` default values passed to `single(key, default)` or `DefaultsCollection` are now typed as `json` (previously coerced to a stringified fallback).
- See the README's "Value Types & Cross-Type Coercion" section for the full coercion reference.

## [0.1.0] - 2026-05-08

- Initial Kotlin SDK release.
- Added deterministic percentage rollouts.
- Added memory, filesystem, null, and Android SharedPreferences caches.
- Added examples and publishing guidance.
