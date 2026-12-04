import com.zenmanage.kotlin.Zenmanage
import com.zenmanage.kotlin.cache.Cache
import com.zenmanage.kotlin.config.ConfigBuilder
import com.zenmanage.kotlin.context.Attribute
import com.zenmanage.kotlin.context.Context
import com.zenmanage.kotlin.flags.DefaultsCollection

private const val RULES = """
{
  "version": "1",
  "flags": [
    {
      "type": "string",
      "key": "greeting",
      "name": "Greeting",
      "target": { "value": { "value": { "string": "hello" } } },
      "rules": [
        {
          "criteria": { "selector": "attribute", "selector_subtype": "country", "comparer": "equal", "values": ["US"] },
          "value": { "value": { "string": "howdy" } }
        }
      ]
    }
  ]
}
"""

// Serves the rules above, so the run needs no network and no environment token.
private class FixedRules : Cache {
    override fun get(key: String): String = RULES

    override fun set(key: String, value: String, ttlSeconds: Long) = Unit

    override fun has(key: String): Boolean = true

    override fun delete(key: String) = Unit

    override fun clear() = Unit
}

fun main() {
    val config = ConfigBuilder.create()
        .withEnvironmentToken("srv_example")
        .withCache(FixedRules())
        .withUsageReporting(false)
        .build()
    val flags = Zenmanage(config).flags()
    val american = Context.single("user", "user-1").addAttribute(Attribute("country", listOf("US")))

    check(flags.single("greeting").asString() == "hello")
    check(flags.withContext(american).single("greeting").asString() == "howdy")
    check(flags.withDefaults(DefaultsCollection().set("missing", 3)).single("missing").asNumber() == 3.0)
    check(!flags.single("absent", false).isEnabled())

    println("The SDK compiled and ran in an app on the oldest supported Kotlin, with kotlin-stdlib " + KotlinVersion.CURRENT)
}
