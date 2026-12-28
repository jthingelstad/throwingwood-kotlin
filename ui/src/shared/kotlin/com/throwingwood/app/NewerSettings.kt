package com.throwingwood.app

import com.throwingwood.engine.*
import com.throwingwood.pitch.Pitch

/** Where the next game is played: the lobby's own scene, or its mode's place until the host picks another. */
internal fun Pitch.sceneOf(fallback:String="day")=
    doc.child("settings").str("scene").ifEmpty {if(modePitch)mode.scene else fallback}
