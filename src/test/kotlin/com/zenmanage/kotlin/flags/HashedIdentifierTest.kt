package com.zenmanage.kotlin.flags

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.zenmanage.kotlin.api.ApiClient
import com.zenmanage.kotlin.cache.InMemoryCache
import com.zenmanage.kotlin.config.Logger
import com.zenmanage.kotlin.context.Context
import com.zenmanage.kotlin.errors.FetchRulesException
import com.zenmanage.kotlin.rules.RuleEngine
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** A rules file that lists the identifiers of its context and segment rules as hashes. */
class HashedIdentifierTest {
    private val warnings = mutableListOf<String>()

    private val logger = object : Logger {
        override fun debug(message: String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) {
            warnings += message
        }
        override fun error(message: String, throwable: Throwable) = Unit
    }

    private val mapper: ObjectMapper =
        jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    private fun digest(identifier: String, salt: String = SALT): String =
        IdentifierMatching.Sha256(salt).listedForm(identifier)

    private fun user(identifier: String?) = Context(type = "user", identifier = identifier)

    /** A string flag whose base value is `fallback` and whose only rule serves `matched`. */
    private fun flag(key: String, selector: String, comparer: String, values: String) =
        """{"type":"string","key":"$key","target":{"value":{"value":{"string":"fallback"}}},"rules":[""" +
            """{"position":1,"criteria":{"selector":"$selector","selector_subtype":null,"comparer":"$comparer",""" +
            """"values":$values},"value":{"value":{"string":"matched"}}}]}"""

    private fun member(identifier: String, type: String? = "user", salt: String = SALT): String =
        """{"identifier":"${digest(identifier, salt)}","type":${type?.let { "\"$it\"" }}}"""

    private fun file(marker: String?, vararg flags: String): String = fileOf(marker, flags.toList())

    private fun fileOf(marker: String?, flags: List<String>): String {
        val identifierHash = marker?.let { ""","identifier_hash":$it""" }.orEmpty()
        return """{"version":"2026-02-24"$identifierHash,"flags":[${flags.joinToString(",")}]}"""
    }

    private fun sha256Marker(salt: String = SALT) = """{"algorithm":"sha256","salt":"$salt"}"""

    private class StubApiClient(var response: RulesResponse?, private val read: () -> Unit = {}) : ApiClient(
        environmentToken = "srv_test",
        apiEndpoint = "https://example.invalid",
        logger = com.zenmanage.kotlin.config.NullLogger(),
        usageReportingEnabled = false,
        sdkVersion = "0",
        clientAgent = "test"
    ) {
        override fun getRules(): RulesResponse {
            read()
            return response ?: throw FetchRulesException("unreachable")
        }
    }

    /** A manager whose cache holds the file under the current key, with an API that can't be reached. */
    private fun cached(json: String, cache: InMemoryCache = InMemoryCache(), key: String = KEY): FlagManager {
        cache.set(key, json, 60)
        return FlagManager(StubApiClient(null), cache, RuleEngine(), 60, logger)
    }

    private fun served(flags: FlagManager, key: String, context: Context?): String =
        (context?.let(flags::withContext) ?: flags).single(key, "unset").asString()

    @Test
    fun theDigestOfEveryVectorMatchesTheFormat() {
        listOf(
            Triple(SALT, "user-123", "713c00343f48e46d8df004d15f113adefc282f0ee4f911978ac1e5eee565dd63"),
            Triple(SALT, "alice@example.com", "b1e9eb041fcabf4b96691134e65f11b0d6b22a2783af6f57bb588e921671fe2a"),
            Triple(SALT, "Alice@example.com", "8604eedc393f685684a24591a7db2341900a115bf77872b0a38d2c4553c359de"),
            Triple(SALT, "j\u00fcrgen-\uD83D\uDE00", "bc8f579e2970c047f464d0be6675fda9c079e6ecb9393065b8502fec30ecaa2b"),
            Triple(SALT, " user-123", "72e6d1fd45e32ea0a198ddcdf216ffaeddc9c6071e202c4fe746752ecc1f9da4"),
            Triple(SALT, "user-123 ", "1e3b1ac7e6a051467c3dc76366c49466212b09bd2b16698f15a18bafac1a331d"),
            Triple(SALT, "ju\u0308rgen-\uD83D\uDE00", "e1eb3cdc87d434721d16145826d0e6e054c6fd14e831dd4c530d07a8ff0d4e34"),
            Triple(SALT, "田中太郎", "4f9ca42c7e5c9a1902e227f792b7f1c098a43b88dfeea0a63c5f189c4b711889"),
            Triple(SALT, "user:123:abc", "2dcf22b69b1a9b4de2b1e902f28b53bc108eb416d71f830b4557eb6545249dd1"),
            Triple(SALT, "user\t123\n", "c23c088513f38bf29255eb9f2c4d42d21fad741885abe22ec95505490ca5dfec"),
            // A salt is text: with a colon and non-ASCII characters, or looking like hex, it is never decoded.
            Triple("Sälz:with colons ✓", "user-123", "dcde83363aa499be5ee0da1d85285c40202326cd9ed5427e57745a2dd41c766f"),
            Triple("Sälz:with colons ✓", "j\u00fcrgen-\uD83D\uDE00", "429b6db105ac981552fee72c428b9da6ce0b61e4e60c17c0564c91e1335d90bc"),
            Triple("ABCDEF0123456789ABCDEF0123456789", "user-123", "7d5c99ed6aa1bb12ea095912bac6a3881b7ac16acb2194b7e55e5e3c55f60b67"),
        ).forEach { (salt, identifier, expected) ->
            assertThat(digest(identifier, salt)).describedAs("$salt $identifier").isEqualTo(expected)
        }
    }

    @Test
    fun aLoneSurrogateIsHashedAsTheReplacementCharacter() {
        // Java would write a question mark, which the JavaScript and Dart SDKs don't.
        assertThat(digest("a\uD800b")).isEqualTo(digest("a�b"))
        assertThat(digest("a\uD800b")).isNotEqualTo(digest("a?b"))
        assertThat(digest("a\uDC00")).isEqualTo(digest("a�"))
        assertThat(digest("\uD800")).isEqualTo("0911663268275e8601c3202766426a8f5fc7332fe0994eb9fa466761c6a870b8")
    }

    @Test
    fun theMarkerDecidesHowIdentifiersAreMatched() {
        assertThat(IdentifierMatching.of(null)).isEqualTo(IdentifierMatching.Raw)
        assertThat(IdentifierMatching.of(IdentifierHash("sha256", SALT))).isEqualTo(IdentifierMatching.Sha256(SALT))

        listOf(
            IdentifierHash("sha512", SALT),
            IdentifierHash("SHA256", SALT),
            IdentifierHash(null, SALT),
            IdentifierHash("sha256", null),
            IdentifierHash("sha256", ""),
            IdentifierHash(),
        ).forEach {
            assertThat(IdentifierMatching.of(it)).describedAs(it.toString()).isEqualTo(IdentifierMatching.Unmatchable)
            assertThat(IdentifierMatching.of(it).listedForm("user-123")).isNull()
        }
    }

    @Test
    fun theMarkerIsReadFromTheFileAndKeptWhenItIsWritten() {
        val response = mapper.readValue(file(sha256Marker()), RulesResponse::class.java)

        assertThat(response.identifierHash).isEqualTo(IdentifierHash("sha256", SALT))

        val written = mapper.readTree(mapper.writeValueAsString(response))
        assertThat(written.path("identifier_hash").path("algorithm").asText()).isEqualTo("sha256")
        assertThat(written.path("identifier_hash").path("salt").asText()).isEqualTo(SALT)
        assertThat(written.has("identifierHash")).isFalse()
        assertThat(mapper.readValue(written.toString(), RulesResponse::class.java).identifierHash)
            .isEqualTo(IdentifierHash("sha256", SALT))
    }

    @Test
    fun aMarkerTheSdkCantReadStillSaysTheIdentifiersAreNotRaw() {
        mapOf(
            """{"algorithm":"sha256","salt":12345}""" to IdentifierHash("sha256", null),
            """{"algorithm":7,"salt":"$SALT"}""" to IdentifierHash(null, SALT),
            """{"algorithm":"sha256"}""" to IdentifierHash("sha256", null),
            """{"algorithm":"sha256","salt":"$SALT","pepper":"x"}""" to IdentifierHash("sha256", SALT),
            "{}" to IdentifierHash(),
            "\"sha256\"" to IdentifierHash(),
            "true" to IdentifierHash(),
            "[]" to IdentifierHash(),
        ).forEach { (marker, expected) ->
            val response = mapper.readValue(file(marker, "{\"key\":\"x\"}"), RulesResponse::class.java)

            assertThat(response.identifierHash).describedAs(marker).isEqualTo(expected)
            assertThat(response.flags).describedAs(marker).hasSize(1)
        }
    }

    @Test
    fun aFileWithNoMarkerOrANullMarkerHasRawIdentifiers() {
        assertThat(mapper.readValue(file(null), RulesResponse::class.java).identifierHash).isNull()
        assertThat(mapper.readValue(file("null"), RulesResponse::class.java).identifierHash).isNull()
    }

    @Test
    fun aContextRuleMatchesTheHashOfTheContextsIdentifier() {
        val flags = cached(
            file(
                sha256Marker(),
                flag("equal", "context", "equal", "[${member("user-123")}]"),
                flag("notequal", "context", "notequal", "[${member("user-123")}]"),
                flag("in", "context", "in", "[${member("user-1")},${member("user-123")}]"),
                flag("notin", "context", "notin", "[${member("user-1")},${member("user-123")}]"),
            ),
        )

        mapOf(
            "user-123" to mapOf("equal" to "matched", "notequal" to "fallback", "in" to "matched", "notin" to "fallback"),
            "user-456" to mapOf("equal" to "fallback", "notequal" to "matched", "in" to "fallback", "notin" to "matched"),
            // Identifiers are matched exactly.
            "User-123" to mapOf("equal" to "fallback", "notequal" to "matched", "in" to "fallback", "notin" to "matched"),
            "user-123 " to mapOf("equal" to "fallback", "notequal" to "matched", "in" to "fallback", "notin" to "matched"),
        ).forEach { (identifier, expected) ->
            expected.forEach { (key, value) ->
                assertThat(served(flags, key, user(identifier))).describedAs("$key for $identifier").isEqualTo(value)
            }
        }
    }

    @Test
    fun aMemberKeepsItsContextType() {
        val flags = cached(
            file(
                sha256Marker(),
                flag("typed", "context", "equal", "[${member("shared", "user")}]"),
                flag("untyped", "context", "equal", "[${member("shared", null)}]"),
            ),
        )
        val team = Context(type = "team", identifier = "shared")

        assertThat(served(flags, "typed", user("shared"))).isEqualTo("matched")
        assertThat(served(flags, "typed", team)).isEqualTo("fallback")
        assertThat(served(flags, "untyped", user("shared"))).isEqualTo("matched")
        assertThat(served(flags, "untyped", team)).isEqualTo("matched")
    }

    @Test
    fun aSegmentMatchesItsMembersAndLookupValues() {
        val members = "[${member("a")},${member("b", "team")},${member("c", null)}]"
        val flags = cached(
            file(
                sha256Marker(),
                flag("in", "segment", "in", members),
                flag("notin", "segment", "notin", members),
                flag("empty", "segment", "notin", "[]"),
            ),
        )

        assertThat(served(flags, "in", user("a"))).isEqualTo("matched")
        assertThat(served(flags, "in", user("b"))).isEqualTo("fallback")
        assertThat(served(flags, "in", Context(type = "team", identifier = "b"))).isEqualTo("matched")
        assertThat(served(flags, "in", user("c"))).isEqualTo("matched")
        assertThat(served(flags, "in", user("z"))).isEqualTo("fallback")
        assertThat(served(flags, "notin", user("a"))).isEqualTo("fallback")
        assertThat(served(flags, "notin", user("z"))).isEqualTo("matched")
        assertThat(served(flags, "empty", user("z"))).isEqualTo("matched")
    }

    @Test
    fun theSameFileWithRawIdentifiersIsUnchanged() {
        val flags = cached(
            file(
                null,
                flag("context", "context", "equal", """[{"identifier":"user-123","type":"user"}]"""),
                flag("segment", "segment", "in", """[{"identifier":"user-123","type":null}]"""),
            ),
        )

        assertThat(served(flags, "context", user("user-123"))).isEqualTo("matched")
        assertThat(served(flags, "segment", user("user-123"))).isEqualTo("matched")
        assertThat(served(flags, "context", user(digest("user-123")))).isEqualTo("fallback")
        assertThat(warnings).isEmpty()
    }

    @Test
    fun noIdentifierMatchesNoHashedRuleNegatedOrNot() {
        val flags = cached(
            file(
                sha256Marker(),
                flag("equal", "context", "equal", "[${member("user-123")}]"),
                flag("notequal", "context", "notequal", "[${member("user-123")}]"),
                flag("notin", "segment", "notin", "[${member("user-123")}]"),
                // The digest of the empty string: it must never be looked up.
                flag("empty", "context", "equal", """[{"identifier":"${digest("")}","type":null}]"""),
                flag("emptyNegated", "context", "notequal", """[{"identifier":"${digest("")}","type":null}]"""),
            ),
        )

        listOf("equal", "notequal", "notin", "empty", "emptyNegated").forEach { key ->
            assertThat(served(flags, key, user(null))).describedAs("$key without an identifier").isEqualTo("fallback")
            assertThat(served(flags, key, user(""))).describedAs("$key with an empty one").isEqualTo("fallback")
            assertThat(served(flags, key, user("  "))).describedAs("$key with a blank one").isEqualTo("fallback")
            assertThat(served(flags, key, null)).describedAs("$key with no context").isEqualTo("fallback")
        }
    }

    @Test
    fun aSegmentWithAMemberTheSdkCantReadMatchesNobodyAsItDidBefore() {
        val readable = member("user-123")
        listOf("7", "null", """{"type":"user"}""", """["x"]""").forEach { malformed ->
            val flags = cached(
                file(
                    sha256Marker(),
                    flag("in", "segment", "in", "[$readable,$malformed]"),
                    flag("notin", "segment", "notin", "[$readable,$malformed]"),
                ),
            )

            listOf("user-123", "user-456").forEach { identifier ->
                assertThat(served(flags, "in", user(identifier))).describedAs("in $identifier with $malformed").isEqualTo("fallback")
                assertThat(served(flags, "notin", user(identifier))).describedAs("notin $identifier with $malformed").isEqualTo("fallback")
            }
        }
    }

    @Test
    fun theRulesResponseOfEarlierReleasesStillLinks() {
        val constructor = RulesResponse::class.java.getConstructor(String::class.java, List::class.java)
        val response = constructor.newInstance("1", emptyList<FlagData>())
        val copy = RulesResponse::class.java.getMethod("copy", String::class.java, List::class.java)
            .invoke(response.copy(identifierHash = IdentifierHash("sha256", SALT)), "2", emptyList<FlagData>())

        assertThat(copy).isEqualTo(RulesResponse("2", emptyList(), IdentifierHash("sha256", SALT)))
    }

    @Test
    fun aRolloutBucketsTheRawIdentifier() {
        val rollout = """{"salt":"rollout-salt","percentage":50,"rules":[],"target":{"value":{"value":{"string":"in"}}}}"""
        val flags = cached(
            file(
                sha256Marker(),
                """{"type":"string","key":"rolled","target":{"value":{"value":{"string":"out"}}},"rules":[],"rollout":$rollout}""",
            ),
        )
        val unhashed = cached(
            file(
                null,
                """{"type":"string","key":"rolled","target":{"value":{"value":{"string":"out"}}},"rules":[],"rollout":$rollout}""",
            ),
        )

        val identifiers = (1..40).map { "user-$it" }
        val rolled = identifiers.map { served(flags, "rolled", user(it)) }

        assertThat(rolled).isEqualTo(identifiers.map { served(unhashed, "rolled", user(it)) })
        assertThat(rolled).contains("in", "out")
    }

    @Test
    fun aMarkerTheSdkCantUseMatchesNoContextOrSegmentRuleAndLogsOneWarning() {
        listOf(
            """{"algorithm":"sha512","salt":"$SALT"}""",
            """{"algorithm":"sha256"}""",
            """{"algorithm":"sha256","salt":12345}""",
            """{"algorithm":"sha256","salt":""}""",
            "true",
        ).forEach { marker ->
            warnings.clear()
            val flags = cached(
                file(
                    marker,
                    flag("equal", "context", "equal", "[${member("user-123")}]"),
                    flag("notequal", "context", "notequal", "[${member("user-123")}]"),
                    flag("in", "segment", "in", "[${member("user-123")}]"),
                    flag("notin", "segment", "notin", "[${member("user-123")}]"),
                    // Anything else in the file still works.
                    """{"type":"string","key":"attribute","target":{"value":{"value":{"string":"fallback"}}},"rules":[""" +
                        """{"position":1,"criteria":{"selector":"attribute","selector_subtype":"plan","comparer":"equal",""" +
                        """"values":["pro"]},"value":{"value":{"string":"matched"}}}]}""",
                ),
            )
            val subject = user("user-123").addAttribute(com.zenmanage.kotlin.context.Attribute("plan", listOf("pro")))

            listOf("equal", "notequal", "in", "notin").forEach { key ->
                assertThat(served(flags, key, subject)).describedAs("$key with $marker").isEqualTo("fallback")
                assertThat(served(flags, key, user("someone-else"))).describedAs("$key with $marker").isEqualTo("fallback")
            }
            assertThat(served(flags, "attribute", subject)).describedAs(marker).isEqualTo("matched")
            assertThat(warnings.filter { it.contains("hash identifiers") }).describedAs(marker).hasSize(1)
        }
    }

    @Test
    fun aComparerThatIsNotAMembershipTestMatchesNothingAgainstAHashedList() {
        val comparers = listOf("contains", "notcontains", "startswith", "notstartswith", "endswith", "notendswith", "gt", "lte")
        val flags = cached(fileOf(sha256Marker(), comparers.map { flag(it, "context", it, "[${member("user-123")}]") }))

        comparers.forEach {
            assertThat(served(flags, it, user("user-123"))).describedAs(it).isEqualTo("fallback")
            assertThat(served(flags, it, user("user-456"))).describedAs(it).isEqualTo("fallback")
        }
    }

    @Test
    fun theRulesAreCachedWithTheirMarkerUnderTheNewKey() {
        val cache = InMemoryCache()
        val response = mapper.readValue(
            file(sha256Marker(), flag("equal", "context", "equal", "[${member("user-123")}]")),
            RulesResponse::class.java,
        )
        val fetched = FlagManager(StubApiClient(response), cache, RuleEngine(), 60, logger)

        assertThat(served(fetched, "equal", user("user-123"))).isEqualTo("matched")
        assertThat(cache.get("zenmanage_rules")).isNull()

        val stored = mapper.readTree(cache.get(KEY))
        assertThat(stored.path("identifier_hash").path("algorithm").asText()).isEqualTo("sha256")
        assertThat(stored.path("identifier_hash").path("salt").asText()).isEqualTo(SALT)

        // A client that starts later reads it back and matches the same way, without asking the API.
        var asked = 0
        val reader = FlagManager(StubApiClient(null) { asked++ }, cache, RuleEngine(), 60, logger)

        assertThat(served(reader, "equal", user("user-123"))).isEqualTo("matched")
        assertThat(served(reader, "equal", user("user-456"))).isEqualTo("fallback")
        assertThat(asked).isZero()
    }

    @Test
    fun aMarkerTheSdkCantUseSurvivesTheCache() {
        val cache = InMemoryCache()
        val response = mapper.readValue(
            file("""{"algorithm":"sha256","salt":12345}""", flag("notequal", "context", "notequal", "[${member("user-123")}]")),
            RulesResponse::class.java,
        )
        served(FlagManager(StubApiClient(response), cache, RuleEngine(), 60, logger), "notequal", user("user-456"))
        warnings.clear()

        val reader = FlagManager(StubApiClient(null), cache, RuleEngine(), 60, logger)

        assertThat(served(reader, "notequal", user("user-456"))).isEqualTo("fallback")
        assertThat(warnings.filter { it.contains("hash identifiers") }).hasSize(1)
    }

    @Test
    fun anOlderVersionsCacheIsNotRead() {
        val json = file(null, flag("equal", "context", "equal", """[{"identifier":"user-123","type":null}]"""))
        val flags = cached(json, key = "zenmanage_rules")

        // Nothing under the new key, and the API can't be reached: the default is served.
        assertThat(served(flags, "equal", user("user-123"))).isEqualTo("unset")
    }

    @Test
    fun aNewResponseReplacesTheMarkerAndTheFlagsTogether() {
        val raw = mapper.readValue(
            file(null, flag("equal", "context", "equal", """[{"identifier":"user-123","type":null}]""")),
            RulesResponse::class.java,
        )
        val hashed = mapper.readValue(
            file(sha256Marker(), flag("equal", "context", "equal", "[${member("user-123")}]")),
            RulesResponse::class.java,
        )
        val rotated = mapper.readValue(
            file(sha256Marker("fedcba9876543210fedcba9876543210"), flag("equal", "context", "equal", "[${member("user-123", salt = "fedcba9876543210fedcba9876543210")}]")),
            RulesResponse::class.java,
        )
        val api = StubApiClient(hashed)
        val flags = FlagManager(api, InMemoryCache(), RuleEngine(), 60, logger)

        assertThat(served(flags, "equal", user("user-123"))).isEqualTo("matched")

        // The salt changes with the digests: the old salt is never used with the new flags.
        api.response = rotated
        flags.refreshRules()
        assertThat(served(flags, "equal", user("user-123"))).isEqualTo("matched")

        // A response with no marker clears the previous one, so the SDK goes back to raw comparison.
        api.response = raw
        flags.refreshRules()
        assertThat(served(flags, "equal", user("user-123"))).isEqualTo("matched")

        api.response = hashed
        flags.refreshRules()
        assertThat(served(flags, "equal", user("user-123"))).isEqualTo("matched")
        assertThat(served(flags, "equal", user(digest("user-123")))).isEqualTo("fallback")
    }

    @Test
    fun allUsesTheMarkerToo() {
        val flags = cached(file(sha256Marker(), flag("equal", "context", "equal", "[${member("user-123")}]")))

        assertThat(flags.withContext(user("user-123")).all().map { it.asString() }).containsExactly("matched")
        assertThat(flags.withContext(user("user-456")).all().map { it.asString() }).containsExactly("fallback")
    }

    private companion object {
        const val SALT = "0123456789abcdef0123456789abcdef"
        const val KEY = "zenmanage_rules_v2"
    }
}
