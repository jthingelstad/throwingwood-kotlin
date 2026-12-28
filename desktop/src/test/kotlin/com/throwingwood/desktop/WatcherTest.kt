package com.throwingwood.desktop

import com.throwingwood.app.*
import com.throwingwood.engine.*
import com.throwingwood.pitch.*
import com.throwingwood.renderer.*
import kotlinx.coroutines.*
import org.json.JSONObject
import kotlin.test.*

/**
 * Somebody watching on a slow line. Players skip a throw's playback; a watcher shows each at its own pace, and with
 * more waiting behind the one on the board that one is cut short, so only the last plays in full (the web's
 * `Game.catchingUp()`). Two watchers get four throws at once: one never hurried, one as the app is.
 */
class WatcherTest {
    @Test fun aWatcherHeldBackCatchesUpWithinTheTurn() {
        val p=PlayedPitch()
        try {
            runBlocking(Dispatchers.Main) {
                val seated=listOf(p.player("a","Lucky Larch"),p.player("b","Kind Kapok"))
                for((i,g) in seated.withIndex()) {
                    g.openInvitation(p.code)
                    p.until("here") {g.pitch?.canWrite==true && p.members.size==i+1}
                    if(g.welcomed)g.enter()
                    val side=if(i==0)"A" else "B"
                    g.pitch!!.edit("joinTeam",obj("id" to g.pitch!!.you,"side" to side))
                    p.until("side $side") {g.pitch!!.you in p.doc.child("teams").strings(side) && seated[0].pitch!!.canWrite}
                }
                seated[0].pitch!!.edit("setOptions",obj("options" to obj("togo" to "off")))
                p.until("no throw to go") {seated[0].pitch!!.canWrite && p.doc.child("settings").str("togo")=="off"}
                val watchers=listOf(p.player("c","Calm Cedar"),p.player("d","Brave Birch"))
                for(g in watchers) {g.openInvitation(p.code,watch=true);p.until("watching") {g.pitch?.live==true}}
                val (before,now)=watchers
                seated[0].pitch!!.start(stamp())
                p.until("start") {p.games.all {it.page==Page.BOARD && it.pitch!!.live}}
                assertTrue(watchers.all {it.pitch!!.watching} && seated.none {it.pitch!!.watching})
                before.session.hurry={false} // as it was before
                for(g in watchers)p.lag(g.pitch!!.you)
                val throws=4
                for(n in 1..throws) {
                    p.until("ready $n") {seated.count {it.session.ready}==1}
                    val g=seated.single {it.session.ready}
                    val dial=g.session.state.child("dial");val t=dial.optJSONObject("timing") ?: JSONObject()
                    val back=(dial.num("powerHi")+dial.num("powerLo"))/2;val stop=(dial.num("releaseHi")+dial.num("releaseLo"))/2
                    val power=n*10+back/t.num("descent",90.0)
                    g.pressed(n*10.0);g.pressed(power);g.pressed(power+(back+stop)/t.num("sweep",400.0))
                    p.until("throw $n") {p.seq==n && seated.all {it.pitch!!.seq==n && !it.session.busy}}
                }
                // neither board moves until the frames are counted below
                p.games.removeAll(watchers)
                try {
                    p.catchUp()
                    for(g in watchers)p.until("received") {g.pitch!!.seq+g.pitch!!.backlog==throws}
                    assertTrue(now.pitch!!.behind)
                    // frames of a 60 Hz board until the watcher shows the last throw, rested
                    suspend fun live(g:Game):Double {
                        var t=0.0;var idle=0
                        while(g.pitch!!.seq<throws || g.session.busy) {
                            // the pitch hands over the next one on its own turn
                            if(!g.session.busy) {check(idle++<2000) {"nothing more came: ${g.pitch!!.seq}"};delay(2);continue}
                            g.session.tick(1.0/60);t+=1.0/60
                            check(t<300) {"never caught up: ${g.pitch!!.seq}"}
                        }
                        return t
                    }
                    val slow=live(before);val fast=live(now)
                    for(g in watchers)assertEquals(p.hash,g.session.engine.call("hash").str("hash"))
                    assertFalse(now.pitch!!.behind)
                    assertTrue(fast>=.8,"the last throw was cut short: $fast s")
                    assertTrue(fast<slow/2.5,"not caught up: $fast s against $slow s")
                } finally {p.games+=watchers}
            }
        } finally {runBlocking(Dispatchers.Main) {p.close()}}
    }
}
