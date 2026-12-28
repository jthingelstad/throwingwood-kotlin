package com.throwingwood.app

import com.throwingwood.engine.*
import com.throwingwood.renderer.*

/** The throw to go: 3, 2, 1 on the board's own clock, and the swing starts by itself. Then it is thrown. */
internal fun Session.throwToGo(from:Double=1.0) {
    var now=from
    var n=0
    while(stroke.phase==TimedThrow.Phase.THROW && n++<400) {now+=.05;togoStep(now);tick(.05)}
    check(stroke.phase!=TimedThrow.Phase.THROW) {"the count ends in a swing: $kind $togoShown"}
    letFly(now)
}
/** The power and the release of a swing that started at [began]. */
internal fun Session.letFly(began:Double) {
    val dial=state.child("dial")
    val t=dial.optJSONObject("timing") ?: obj()
    val back=(dial.num("powerHi")+dial.num("powerLo"))/2
    val stop=(dial.num("releaseHi")+dial.num("releaseLo"))/2
    val power=began+back/t.num("descent",90.0)
    tap(power);tap(power+(back+stop)/t.num("sweep",400.0))
}
