package com.throwingwood.desktop

import com.throwingwood.app.*
import com.throwingwood.engine.*
import com.throwingwood.pitch.*
import com.throwingwood.renderer.*
import kotlinx.coroutines.*
import org.json.JSONObject
import kotlin.test.*

/** A throw and a line that drops, on a pitch that plays the match: the throw counts once, and both boards end alike. */
class DroppedThrowTest {
    private suspend fun PlayedPitch.pair():List<Game> {
        val games=listOf(player("a","Lucky Larch"),player("b","Kind Kapok"))
        for((i,g) in games.withIndex()) {
            g.openInvitation(code)
            until("here") {g.pitch?.canWrite==true && members.size==i+1}
            if(g.welcomed)g.enter()
            val side=if(i==0)"A" else "B"
            g.pitch!!.edit("joinTeam",obj("id" to g.pitch!!.you,"side" to side))
            until("side $side") {g.pitch!!.you in doc.child("teams").strings(side) && games.all {it.pitch?.canWrite!=false}}
        }
        games[0].pitch!!.edit("setOptions",obj("options" to obj("togo" to "off")))
        until("no throw to go") {games[0].pitch!!.canWrite && doc.child("settings").str("togo")=="off"}
        games[0].pitch!!.start(stamp())
        until("start") {games.all {it.page==Page.BOARD && it.pitch!!.canWrite}}
        return games
    }
    private suspend fun PlayedPitch.ready():Game {
        until("one may throw") {games.count(::mayThrow)==1}
        return games.single(::mayThrow)
    }
    private fun Game.throwNow(at:Double) {
        val dial=session.state.child("dial");val t=dial.optJSONObject("timing") ?: JSONObject()
        val back=(dial.num("powerHi")+dial.num("powerLo"))/2;val stop=(dial.num("releaseHi")+dial.num("releaseLo"))/2
        val power=at+back/t.num("descent",90.0)
        pressed(at);pressed(power);pressed(power+(back+stop)/t.num("sweep",400.0))
    }
    private suspend fun PlayedPitch.landed(n:Int) {
        until("throw $n") {seq==n && games.all {it.pitch!!.seq==n && !it.session.busy && it.pitch!!.canWrite}}
        assertEquals(setOf(hash),games.map {it.session.engine.call("hash").str("hash")}.toSet())
    }
    private fun with(test:suspend PlayedPitch.()->Unit) {
        val p=PlayedPitch()
        try {runBlocking(Dispatchers.Main) {p.pair();p.test()}} finally {runBlocking(Dispatchers.Main) {p.close()}}
    }
    private fun PlayedPitch.ids()=frames("act").map {it.str("id")}

    /** The pitch never got it: it goes again, unchanged, and play goes on. */
    @Test fun aThrowLostOnItsWayGoesAgain()=with {
        loseNext=true
        ready().throwNow(10.0);landed(1)
        assertEquals(2,ids().size)
        assertEquals(1,ids().toSet().size)
        ready().throwNow(20.0);landed(2)
        assertEquals(3,ids().size)
    }
    /** The pitch has it and the answer was lost: it still counts once. */
    @Test fun aThrowWhoseAnswerIsLostCountsOnce()=with {
        dropNext=true
        ready().throwNow(10.0);landed(1)
        assertEquals(1,acts().size)
        ready().throwNow(20.0);landed(2)
        assertEquals(2,acts().size)
    }
    /** The line goes while the baton is in the air: the throw is kept and goes once it is back. */
    @Test fun aThrowReleasedAsTheLineDropsCountsAfterIt()=with {
        val g=ready()
        away(g.pitch!!.you)
        g.throwNow(10.0);landed(1)
        assertEquals(1,ids().toSet().size)
        assertEquals(1,acts().size)
        ready().throwNow(20.0);landed(2)
    }
    /** Let go of and gone the same moment, before the throw is worked out: it still counts. */
    private suspend fun PlayedPitch.goneAtOnce(go:(Game)->Unit) {
        val g=ready();val other=games.single {it!==g}
        g.session.slice=obj("steps" to 1)
        g.throwNow(10.0)
        assertTrue(g.session.pending,"the throw is still being worked out")
        assertEquals(0,acts().size)
        go(g)
        until("the throw counts") {seq==1 && other.pitch!!.seq==1}
        assertEquals(1,ids().size)
    }
    @Test fun aThrowCountsWhenTheAppClosesAtOnce()=with {goneAtOnce {leave(it)}}
    @Test fun aThrowCountsWhenThePlayerGoesHomeAtOnce()=with {goneAtOnce {it.home()}}
    @Test fun aThrowCountsWhenThePlayerWatchesAtOnce()=with {goneAtOnce {it.justWatch(it.pitch!!)}}
    @Test fun aThrowCountsWhenTheWindowIsMinimizedAtOnce()=with {goneAtOnce {it.minimized()}}
    /** The other player misses a throw while away, and has it when they are back. */
    @Test fun aThrowMadeWhileTheOtherIsAwayIsTheirsOnReturn()=with {
        val g=ready();val other=games.single {it!==g}
        away(other.pitch!!.you)
        g.throwNow(10.0);landed(1)
        ready().throwNow(20.0);landed(2)
    }
}
