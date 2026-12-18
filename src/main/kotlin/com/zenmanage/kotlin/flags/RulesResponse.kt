package com.zenmanage.kotlin.flags

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.annotation.JsonDeserialize

public data class RulesResponse(
    var version: String? = null,
    @field:JsonDeserialize(using = FlagListDeserializer::class)
    var flags: List<FlagData>? = null,
    /** How the file lists the identifiers of its context and segment rules. Null when it lists them as they are. */
    @param:JsonProperty("identifier_hash")
    @get:JsonProperty("identifier_hash")
    var identifierHash: IdentifierHash? = null
)
