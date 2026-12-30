package com.throwingwood.engine

// Written by scripts/vendor.py sync from its OLDER (never by hand): the older engines
// this build carries beside the newest, by major.minor, newest first (docs/ENGINES.md).
object Supported {
    const val NEWEST = "4.3"
    val older: List<String> = listOf()

    // The engine the physics in C was made from, and the C's hash in its engine.json:
    // any other engine runs its physics in Lua (Engine.kt).
    const val PHYSICS_ENGINE = "4.3.5"
    const val PHYSICS_HASH = "eabff7475c40d24b69c62eab06e63bfd81f22c1a16f56350ec3c46a8ed887832"
}
