package com.zenmanage.kotlin.example

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.zenmanage.kotlin.Zenmanage
import com.zenmanage.kotlin.cache.SharedPreferencesCache
import com.zenmanage.kotlin.config.ConfigBuilder
import com.zenmanage.kotlin.config.Logger
import com.zenmanage.kotlin.context.Attribute
import com.zenmanage.kotlin.context.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Runs the SDK on a device or emulator against [FakeZenmanageServer]. Compiling and dexing the
 * library says nothing about whether the platform has the classes it uses, so this is what proves
 * the SDK works on Android. CI runs it at the lowest API level the README promises and a recent one.
 */
@RunWith(AndroidJUnit4::class)
class SdkOnDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val preferences = app.getSharedPreferences("zenmanage-test", android.content.Context.MODE_PRIVATE)
    private val cacheDirectory = File(app.cacheDir, "zenmanage-test")
    private lateinit var server: FakeZenmanageServer

    private val context = Context.single("user", "user-1", "Alice")
        .addAttribute(Attribute("country", listOf("US")))

    @Before
    fun startServer() {
        preferences.edit().clear().commit()
        cacheDirectory.deleteRecursively()
        server = FakeZenmanageServer(RULES)
    }

    @After
    fun stopServer() {
        server.close()
    }

    @Test
    fun fetchesRulesAndEvaluatesFlagsWithTheDefaultMemoryCache() {
        val flags = Zenmanage(config().build()).flags().withContext(context)

        assertTrue(flags.single("bool-flag", false).isEnabled())
        assertEquals("matched-by-rule", flags.single("string-flag", "default").asString())
        assertEquals(42.0, flags.single("number-flag", 0).asNumber(), 0.0)
        assertEquals(mapOf("theme" to "dark"), flags.single("json-flag", emptyMap<String, Any>()).asJson())
        assertEquals("rolled-out", flags.single("rollout-flag", "default").asString())
        assertEquals(5, flags.all().size)
    }

    @Test
    fun reportsUsageWithTheKeyAgentContextAndDefault() {
        val zenmanage = Zenmanage(config().withUsageReporting(true).build())

        zenmanage.flags()
            .withContext(Context.single("user", "user-1", "Zoë 日本"))
            .single("bool-flag", false)

        val request = server.awaitUsageRequest()
        assertNotNull("No usage report arrived", request)
        assertEquals("POST", request!!.method)
        assertEquals("/v1/flags/bool-flag/usage", request.path)
        assertEquals("mob_test", request.header("X-ZEN-API-KEY"))
        assertTrue(request.header("X-ZEN-CLIENT-AGENT")!!.startsWith("zenmanage-kotlin/"))
        assertEquals("""{"bool-flag":false}""", request.header("X-ZEN-DEFAULT-VALUE"))
        // A header can only carry ASCII, so the name arrives as JSON escapes.
        val sentContext = request.header("X-ZEN-CONTEXT")!!
        assertTrue(sentContext, sentContext.contains("Zo\\u00EB \\u65E5\\u672C"))
        assertEquals("0", request.header("Content-Length"))
    }

    @Test
    fun servesTheDefaultWhenTheApiCannotBeReached() {
        server.close()

        val flag = Zenmanage(config().build()).flags().single("bool-flag", true)

        assertTrue(flag.isEnabled())
    }

    @Test
    fun readsRulesBackFromTheSharedPreferencesCache() {
        val config = config().withCache(SharedPreferencesCache(preferences))
        Zenmanage(config.build()).flags().single("bool-flag", false)
        server.close()

        assertTrue(Zenmanage(config.build()).flags().single("bool-flag", false).isEnabled())
    }

    @Test
    fun readsRulesBackFromTheFilesystemCache() {
        val config = config()
            .withCacheBackend("filesystem")
            .withCacheDirectory(cacheDirectory.absolutePath)
        Zenmanage(config.build()).flags().single("bool-flag", false)
        server.close()

        assertTrue(Zenmanage(config.build()).flags().single("bool-flag", false).isEnabled())
    }

    @Test
    fun matchesHashedIdentifiersAndReadsThemBackFromTheSharedPreferencesCache() {
        server.close()
        server = FakeZenmanageServer(HASHED_RULES)
        val config = config().withCache(SharedPreferencesCache(preferences))
        val zenmanage = Zenmanage(config.build()).flags()

        assertEquals("matched", zenmanage.withContext(context).single("hashed-flag", "default").asString())
        assertEquals("fallthrough", zenmanage.withContext(Context.single("user", "user-2")).single("hashed-flag", "default").asString())
        // Matched with a digest of a name only the Android UTF-8 encoder can get wrong.
        assertEquals("matched", zenmanage.withContext(Context.single("user", "Zoë 日本")).single("hashed-flag", "default").asString())

        server.close()
        val cached = Zenmanage(config.build()).flags()
        assertEquals("matched", cached.withContext(context).single("hashed-flag", "default").asString())
        assertEquals("fallthrough", cached.withContext(Context.single("user", "user-2")).single("hashed-flag", "default").asString())
        assertTrue(preferences.getString("zenmanage:zenmanage_rules_v2:value", null)!!.contains("identifier_hash"))
    }

    private fun config(): ConfigBuilder = ConfigBuilder.create()
        .withEnvironmentToken("mob_test")
        .withApiEndpoint(server.endpoint)
        .withUsageReporting(false)
        .withLogger(LogcatLogger)

    private object LogcatLogger : Logger {
        override fun debug(message: String) {
            android.util.Log.d(TAG, message)
        }

        override fun info(message: String) {
            android.util.Log.i(TAG, message)
        }

        override fun warn(message: String) {
            android.util.Log.w(TAG, message)
        }

        override fun error(message: String, throwable: Throwable) {
            android.util.Log.e(TAG, message, throwable)
        }

        private const val TAG = "ZenmanageSdkTest"
    }

    private companion object {
        /** Identifiers listed as the SHA-256 of `0123456789abcdef0123456789abcdef:<identifier>`. */
        private val HASHED_RULES = """
            {
              "version": "1",
              "identifier_hash": { "algorithm": "sha256", "salt": "0123456789abcdef0123456789abcdef" },
              "flags": [
                {
                  "version": "1", "type": "string", "key": "hashed-flag", "name": "hashed-flag",
                  "target": { "value": { "value": { "string": "fallthrough" } } },
                  "rules": [
                    {
                      "position": 1,
                      "criteria": {
                        "selector": "context", "selector_subtype": null, "comparer": "in",
                        "values": [
                          { "identifier": "6fef94d3fa62ad6e494b6a51d1e414335b06c1a65864b81737de6aaa92c68718", "type": "user" },
                          { "identifier": "7f75391664af5438f659e8f3fb431c4654e8f4142aa7a3813258c7a841ced439", "type": "user" }
                        ]
                      },
                      "value": { "value": { "string": "matched" } }
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        private val RULES = """
            {
              "version": "1",
              "flags": [
                {
                  "version": "1", "type": "boolean", "key": "bool-flag", "name": "bool-flag",
                  "target": { "value": { "value": { "boolean": true } } },
                  "rules": []
                },
                {
                  "version": "1", "type": "string", "key": "string-flag", "name": "string-flag",
                  "target": { "value": { "value": { "string": "fallthrough" } } },
                  "rules": [
                    {
                      "position": 1,
                      "clauses": [
                        { "selector": "attribute", "selector_subtype": "country", "comparer": "equal", "values": ["US"] }
                      ],
                      "value": { "value": { "string": "matched-by-rule" } }
                    }
                  ]
                },
                {
                  "version": "1", "type": "number", "key": "number-flag", "name": "number-flag",
                  "target": { "value": { "value": { "number": 42 } } },
                  "rules": []
                },
                {
                  "version": "1", "type": "json", "key": "json-flag", "name": "json-flag",
                  "target": { "value": { "value": { "json": { "theme": "dark" } } } },
                  "rules": []
                },
                {
                  "version": "1", "type": "string", "key": "rollout-flag", "name": "rollout-flag",
                  "target": { "value": { "value": { "string": "control" } } },
                  "rules": [],
                  "rollout": {
                    "salt": "salt", "percentage": 100, "status": "active", "rules": [],
                    "target": { "value": { "value": { "string": "rolled-out" } } }
                  }
                }
              ]
            }
        """.trimIndent()
    }
}
