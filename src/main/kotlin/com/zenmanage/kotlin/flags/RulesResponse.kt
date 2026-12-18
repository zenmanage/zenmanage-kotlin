package com.zenmanage.kotlin.flags

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.annotation.JsonDeserialize

public data class RulesResponse @JvmOverloads constructor(
    var version: String? = null,
    @field:JsonDeserialize(using = FlagListDeserializer::class)
    var flags: List<FlagData>? = null,
    /** How the file lists the identifiers of its context and segment rules. Null when it lists them as they are. */
    @param:JsonProperty("identifier_hash")
    @get:JsonProperty("identifier_hash")
    var identifierHash: IdentifierHash? = null
) {
    /** The `copy` of the releases before [identifierHash], kept so that code compiled against them still links. */
    @Deprecated("Use copy(version, flags, identifierHash).", level = DeprecationLevel.HIDDEN)
    public fun copy(version: String? = this.version, flags: List<FlagData>? = this.flags): RulesResponse =
        copy(version, flags, identifierHash)
}
