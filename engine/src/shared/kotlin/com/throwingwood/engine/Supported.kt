package com.throwingwood.engine

// Written by scripts/vendor.py sync from its OLDER (never by hand): the older engines
// this build carries beside the newest, by major.minor, newest first (docs/ENGINES.md).
object Supported {
    const val NEWEST = "4.1"
    val older: List<String> = listOf()

    // The engine the physics in C was made from, and the C's hash in its engine.json:
    // any other engine runs its physics in Lua (Engine.kt).
    const val PHYSICS_ENGINE = "4.1.8"
    const val PHYSICS_HASH = "509c3763660a462778bb210cf6d2ca4fc78b42b847b041924f157493a1a48ac8"
}
