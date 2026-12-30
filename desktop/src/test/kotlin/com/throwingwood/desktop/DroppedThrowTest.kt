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
    private suspend fun PlayedPitch.pair(togo:Boolean=false):List<Game> {
        val games=listOf(player("a","Lucky Larch"),player("b","Kind Kapok"))
        for((i,g) in games.withIndex()) {
            g.openInvitation(code)
            until("here") {g.pitch?.canWrite==true && members.size==i+1}
            if(g.welcomed)g.enter()
            val side=if(i==0)"A" else "B"
            g.pitch!!.edit("joinTeam",obj("id" to g.pitch!!.you,"side" to side))
            until("side $side") {g.pitch!!.you in doc.child("teams").strings(side) && games.all {it.pitch?.canWrite!=false}}
        }
        val first=if(togo)"on" else "off"
        games[0].pitch!!.edit("setOptions",obj("options" to obj("togo" to first)))
        until("throw to go $first") {games[0].pitch!!.canWrite && doc.child("settings").str("togo")==first}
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
    private fun with(togo:Boolean=false,test:suspend PlayedPitch.()->Unit) {
        val p=PlayedPitch()
        try {runBlocking(Dispatchers.Main) {p.pair(togo);p.test()}} finally {runBlocking(Dispatchers.Main) {p.close()}}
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
    /** The whole match is asked for while the throw is worked out: the throw goes on top of it. */
    private suspend fun PlayedPitch.overAState(late:Boolean) {
        val g=ready()
        g.session.slice=obj("steps" to 1)
        g.throwNow(10.0)
        assertTrue(g.session.pending,"the throw is still being worked out")
        if(late)lag(g.pitch!!.you)
        g.pitch!!.showAgain()
        g.session.slice=obj("budgetMs" to 4)
        if(late) {until("the throw is worked out") {!g.session.pending};catchUp()}
        landed(1)
        assertEquals(1,ids().toSet().size)
        ready().throwNow(20.0);landed(2)
    }
    @Test fun aThrowCountsWhenTheWholeMatchComesMeanwhile()=with {overAState(false)}
    @Test fun aThrowCountsWhenTheWholeMatchComesAfterIt()=with {overAState(true)}
    /** The other player misses a throw while away, and has it when they are back. */
    @Test fun aThrowMadeWhileTheOtherIsAwayIsTheirsOnReturn()=with {
        val g=ready();val other=games.single {it!==g}
        away(other.pitch!!.you)
        g.throwNow(10.0);landed(1)
        ready().throwNow(20.0);landed(2)
    }
    @Test fun aThrowCountsWhenAMenuIsOpenedAtOnce()=with {goneAtOnce {it.push(Page.FEEDBACK)}}
    /** The pitch says once that too much was sent. What it drops after that word it drops in silence. */
    @Test fun aThrowDroppedAfterTheWordAboutTheRateGoesAgain()=with {
        val g=ready()
        tooMuch(g.pitch!!.you);refuseNext="unsaid"
        g.throwNow(10.0);landed(1)
        assertEquals(1,ids().toSet().size)
        ready().throwNow(20.0);landed(2)
    }
    /** Refused for its rate, and the player goes before it was to go again. */
    private suspend fun PlayedPitch.goneAfter(refusal:String,go:(Game)->Unit) {
        val g=ready();val other=games.single {it!==g}
        refuseNext=refusal
        g.throwNow(10.0)
        until("refused") {ids().size==1 && refuseNext==null}
        delay(100)
        go(g)
        until("the throw counts") {seq==1 && other.pitch!!.seq==1}
        assertEquals(1,ids().toSet().size)
    }
    @Test fun aThrowRefusedForItsRateCountsThoughThePlayerLeaves()=with {goneAfter("rate") {it.home()}}
    @Test fun aThrowDroppedForItsRateCountsThoughThePlayerLeaves()=with {goneAfter("rate-unsaid") {it.home()}}
    /** Somebody comes to watch in the middle of a swing. */
    @Test fun aWatcherComingInLeavesTheSwingAlone()=with {
        val g=ready()
        g.pressed(10.0)
        assertNotEquals(TimedThrow.Phase.THROW,g.session.stroke.phase)
        visitor("watcher")
        until("seen") {g.pitch!!.members.length()==3}
        assertNotEquals(TimedThrow.Phase.THROW,g.session.stroke.phase,"the swing goes on")
    }
    /** Here on another device, or taken off the pitch, with only the close to say so: it does not come back by itself. */
    @Test fun aReplacedPlayerDoesNotJoinAgain()=with {
        val g=ready()
        val before=joins
        closeFor(g.pitch!!.you,"kicked")
        until("ended") {g.pitch?.connected!=true}
        delay(1500)
        assertEquals(before,joins)
    }
    /** Back from a replay with no line: the board held the replay, so the whole match is asked for. */
    @Test fun theMatchComesBackAfterAReplayWithNoLine()=with {
        val g=ready();val snap=g.session.engine.call("snapshotWithHash").str("snap")
        g.throwNow(10.0);landed(1)
        val id=g.pitch!!.you
        shut+=id;away(id)
        until("no line") {!g.pitch!!.connected}
        g.session.engine.call("restore",obj("snap" to snap))
        shut-=id
        g.pitch!!.showAgain()
        until("back") {g.pitch!!.connected && g.session.engine.call("hash").str("hash")==hash}
        ready().throwNow(20.0);landed(2)
    }
    /** Both miss the throw to go: the next round waits for its own count, not the GO that is past. */
    @Test fun theNextRoundDoesNotStartOnTheLastOnesClock()=with(togo=true) {
        val g=games[0];val id=g.pitch!!.you
        until("counting") {games.all {it.pitch!!.togo?.left!=null}}
        lag(id)
        skip(60_000)
        until("round 2") {need().optInt("round")==2 && games[1].pitch!!.togo?.left!=null}
        catchUpTo(id,"act")
        until("the round is over here") {g.session.engine.call("need").optInt("round")==2}
        assertNull(g.pitch!!.togo?.left)
        catchUp()
        until("its own count") {g.pitch!!.togo?.let {it.round==2 && it.left!=null}==true}
    }
    /** The whole match comes with the throw already in it, before the word that it was taken: play goes on. */
    @Test fun playGoesOnWhenTheWholeMatchHoldsTheThrowAlready()=with {
        val g=ready();val id=g.pitch!!.you
        lag(id)
        g.throwNow(10.0)
        until("the pitch has it") {seq==1}
        g.pitch!!.showAgain()
        until("asked for the match") {frames("resync").isNotEmpty()}
        delay(50)
        catchUp()
        landed(1)
        ready().throwNow(20.0);landed(2)
        assertEquals(2,ids().size)
    }
    /** Refused for its rate behind an open menu, where nothing moves; the player goes home from there much later. */
    private fun goneFromTheMenu(refusal:String)=with {
        val g=ready();val other=games.single {it!==g}
        refuseNext=refusal
        g.throwNow(10.0)
        until("refused") {ids().size==1 && refuseNext==null}
        g.push(Page.MENU)
        delay(1500)
        g.home()
        until("the throw counts") {seq==1 && other.pitch!!.seq==1}
        assertEquals(1,ids().toSet().size)
    }
    @Test fun aThrowRefusedBehindTheMenuCountsThoughThePlayerLeaves()=goneFromTheMenu("rate")
    @Test fun aThrowDroppedBehindTheMenuCountsThoughThePlayerLeaves()=goneFromTheMenu("rate-unsaid")
    /** Dropped for its rate, and the player goes before the pitch's word about it is heard. */
    @Test fun aThrowDroppedCountsThoughThePlayerLeavesBeforeTheWord()=with {
        val g=ready();val other=games.single {it!==g}
        lag(g.pitch!!.you)
        refuseNext="rate-unsaid"
        g.throwNow(10.0)
        until("dropped") {ids().size==1 && refuseNext==null}
        g.home()
        until("the throw counts") {seq==1 && other.pitch!!.seq==1}
        assertEquals(1,ids().toSet().size)
    }
    /** The same with a throw still being worked out as the word comes: it does not bring the player back either. */
    @Test fun aReplacedPlayerDoesNotJoinAgainForAThrow()=with {
        val g=ready()
        val before=joins
        g.session.slice=obj("steps" to 1)
        g.throwNow(10.0)
        assertTrue(g.session.pending,"the throw is still being worked out")
        closeFor(g.pitch!!.you,"replaced")
        until("ended") {g.pitch!!.stopped}
        g.session.slice=obj("budgetMs" to 4)
        until("the throw is worked out") {!g.session.pending}
        g.pitch!!.showAgain()
        delay(1500)
        assertEquals(before,joins)
        assertTrue(g.pitch!!.stopped)
    }
    /** The line drops through a round both miss: whoever is back swings to the next one's count. */
    @Test fun theNextRoundHasItsCountForWhoeverIsBack()=with(togo=true) {
        val g=games[0];val id=g.pitch!!.you
        until("counting") {games.all {it.pitch!!.togo?.left!=null}}
        lag(id)
        skip(60_000)
        until("round 2") {need().optInt("round")==2 && games[1].pitch!!.togo?.left!=null}
        val before=joins
        // away so long that nobody waits for them: the count runs on, and is told only as they join
        away(id,ago=60_000);catchUp()
        until("back") {joins>before && g.pitch!!.connected && g.session.engine.call("need").optInt("round")==2}
        until("its count") {g.pitch!!.togo?.let {it.round==2 && it.left!=null}==true}
    }
}
