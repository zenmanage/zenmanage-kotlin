package com.zenmanage.kotlin.flags

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectReader
import com.fasterxml.jackson.databind.deser.std.StdDeserializer
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper

/**
 * Reads the flags of a rules file one at a time, so a flag the SDK can't read costs only that flag.
 *
 * Such a flag is kept under its key with [FlagType.UNKNOWN], which evaluation treats as missing. An
 * entry that isn't an object has no key to keep and is dropped.
 */
internal class FlagListDeserializer : StdDeserializer<List<FlagData>>(List::class.java) {
    override fun deserialize(p: JsonParser, ctx: DeserializationContext): List<FlagData> {
        if (!p.isExpectedStartArrayToken) {
            ctx.reportWrongTokenException(this, JsonToken.START_ARRAY, "The flags of a rules file must be a list")
        }

        val flags: JsonNode = p.codec.readTree(p)
        return flags.filter { it.isObject }.map(::readFlag)
    }

    private fun readFlag(node: JsonNode): FlagData =
        runCatching { flagReader.readValue<FlagData>(node) }
            .getOrElse { FlagData(key = node.path("key").asText(), type = FlagType.UNKNOWN) }

    private companion object {
        /** The API sends `[]` where an object has nothing in it, such as `target` on a flag with no value. */
        val flagReader: ObjectReader = jacksonObjectMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.ACCEPT_EMPTY_ARRAY_AS_NULL_OBJECT)
            .readerFor(FlagData::class.java)
    }
}
