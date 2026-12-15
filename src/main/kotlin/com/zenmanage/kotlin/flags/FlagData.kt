package com.zenmanage.kotlin.flags

public data class FlagData(
    var version: String = "1",
    // A flag with no type in the rules file is one the SDK can't read, not a string flag.
    var type: FlagType = FlagType.UNKNOWN,
    var key: String = "",
    var name: String = "",
    var target: FlagTarget? = null,
    var rules: List<Rule>? = null,
    var rollout: RolloutData? = null
)
