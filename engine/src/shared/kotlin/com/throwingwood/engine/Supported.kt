package com.throwingwood.engine

// Written by scripts/vendor.py sync from its OLDER (never by hand): the older engines
// this build carries beside the newest, by major.minor, newest first (docs/ENGINES.md).
object Supported {
    const val NEWEST = "4.3"
    val older: List<String> = listOf()

    // The engine the physics in C was made from, and the C's hash in its engine.json:
    // any other engine runs its physics in Lua (Engine.kt).
    const val PHYSICS_ENGINE = "4.3.4"
    const val PHYSICS_HASH = "8d64b2a7ba23e0f781ba0bee9a4c90d74f009fbc6367e2544ea69e86027cc172"
}
