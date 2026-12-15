package com.zenmanage.kotlin.flags

import com.fasterxml.jackson.databind.annotation.JsonDeserialize

public data class RulesResponse(
    var version: String? = null,
    @field:JsonDeserialize(using = FlagListDeserializer::class)
    var flags: List<FlagData>? = null
)
