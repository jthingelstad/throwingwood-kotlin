package com.throwingwood.desktop

import com.throwingwood.app.*
import com.throwingwood.engine.*
import com.throwingwood.pitch.*
import com.throwingwood.renderer.*
import kotlinx.coroutines.*
import org.json.JSONArray
import kotlin.test.*

private fun shared(p:PlayedPitch,work:suspend PlayedPitch.()->Unit) {try {runBlocking(Dispatchers.Main) {p.work()}} finally {runBlocking(Dispatchers.Main) {p.close()}}}

/** Races shared: every person in a lane of their own, bots in the rest of Kubb 99's eight, all of it played by the pitch. */
class ManyPitchTest {
    private val letters=('A'..'H').map(Char::toString)

    @Test fun peopleRaceWithBotsInTheRest()=shared(PlayedPitch("speed","many")) {
        val a=player("a","Lucky Larch");a.openInvitation(code)
        until("host") {a.pitch?.canWrite==true && ModePitch.racers(a.pitch!!.doc).size==1}
        val b=player("b","Lucky Larch");b.openInvitation(code)
        until("two") {ModePitch.racers(a.pitch!!.doc).size==2 && b.pitch?.live==true}
        val fan=player("fan","Kind Kapok");fan.openInvitation(code,watch=true)
        until("watching") {fan.pitch?.live==true && a.pitch!!.canWrite}
        // six bots would fill it, at the level the host picks
        assertEquals(6,a.pitch!!.computers().size)
        a.pitch!!.edit("setOptions",ModePitch.computers("pro"))
        until("level") {b.pitch!!.doc.child("variantOptions").str("level")=="pro" && a.pitch!!.canWrite}
        assertTrue(b.pitch!!.computers().all {it.str("level")=="pro"})

        a.pitch!!.startRace {stamp()}
        until("start") {games.all {it.page==Page.BOARD && it.pitch!!.n==1}}
        assertEquals(letters.toSet(),lanes.keySet())
        assertEquals(setOf("A","B"),setOf(a.pitch!!.playingSide,b.pitch!!.playingSide))
        assertNull(fan.pitch!!.playingSide)
        for(g in games)assertEquals(listOf("Lucky Larch","Lucky Larch II"),listOf("A","B").map {g.session.variant.lane(it).str("name")})

        // the pitch throws for the bots, and everybody sees it; no app sends a throw that is not its own
        until("bots throw") {acts().count {it.lane !in setOf("A","B")}>8 && games.all {it.pitch!!.seq>4}}
        assertTrue(frames("act").isEmpty())

        // somebody who comes in the middle sees the same race
        val late=player("late","Mighty Maple");late.openInvitation(code)
        until("settled") {late.page==Page.BOARD && late.pitch!!.live && late.pitch!!.seq>8}
        assertNull(late.pitch!!.playingSide)

        // somebody away less than the time keeps the lane; after it the pitch puts them out
        val lane=b.pitch!!.playingSide!!
        val gone=b.pitch!!.you
        leave(b);until("closed") {members[gone]?.ws==null}
        until("away") {a.pitch!!.laneAway(lane) && fan.pitch!!.laneAway(lane)}
        assertTrue(a.session.variant.lane(lane).isIn)
        awayMs=0
        until("out") {listOf(a,fan,late).all {!it.session.variant.lane(lane).isNull("out")}}
        assertTrue(fan.session.variant.lane(a.pitch!!.playingSide!!).isIn)
    }

    /** Kubb 99 is played to its end with everybody out, and the last one in is the same on every screen. */
    /** Two come at once and the other's write lands first: the place is asked for again, with nothing said. */
    @Test fun aPlaceTakenByItselfIsAskedForAgain()=shared(PlayedPitch("baseball")) {
        val host=player("a","Lucky Larch");host.openInvitation(code)
        until("host") {host.pitch?.canWrite==true && ModePitch.racers(doc).size==1}
        beatNext=true
        val late=player("b","Kind Kapok");late.openInvitation(code)
        until("both") {!beatNext && late.pitch?.canWrite==true && ModePitch.racers(doc).size==2}
        assertEquals("",late.pitch!!.status)
        // it is asked for once a visit: who gives it up is left without
        late.pitch!!.edit("joinTeam",obj("id" to late.pitch!!.you,"side" to org.json.JSONObject.NULL))
        until("only watching") {late.pitch!!.canWrite && ModePitch.racers(doc).size==1}
        host.pitch!!.edit("setOptions",obj("options" to obj("innings" to 3)))
        until("written") {host.pitch!!.canWrite && late.pitch!!.canWrite}
        delay(200)
        assertEquals(1,ModePitch.racers(doc).size)
    }
    /** A side is tapped just as somebody else's change lands: it is taken all the same, with no "Try again". */
    @Test fun aSideTappedAsTheLobbyChangesIsTaken()=shared(PlayedPitch()) {
        val host=player("a","Lucky Larch");host.openInvitation(code)
        val late=player("b","Kind Kapok");late.openInvitation(code)
        until("here") {listOf(host,late).all {it.pitch?.canWrite==true} && members.size==2}
        val you=late.pitch!!.you
        beatNext=true
        late.pitch!!.edit("joinTeam",obj("id" to you,"side" to "B"))
        until("taken") {!beatNext && late.pitch!!.canWrite && you in doc.child("teams").strings("B")}
        assertEquals("",late.pitch!!.status)
    }
    /** Another game was picked and begun while somebody's line was down: they come back to its board, not the lobby. */
    @Test fun aNewGameBegunWhileAwayIsOpenedOnReturn()=shared(PlayedPitch("baseball")) {
        val host=player("a","Lucky Larch");host.openInvitation(code)
        until("host") {host.pitch?.canWrite==true && ModePitch.racers(doc).size==1}
        val other=player("b","Kind Kapok");other.openInvitation(code)
        until("both") {other.pitch?.canWrite==true && host.pitch!!.canWrite && ModePitch.racers(doc).size==2}
        away(other.pitch!!.you,next=host.pitch!!.you)
        assertTrue(host.pitch!!.playNext(KubbMode.SPEED))
        until("picked") {host.pitch!!.canWrite && host.pitch!!.mode==KubbMode.SPEED}
        host.pitch!!.startRace {stamp()}
        until("begun") {host.page==Page.BOARD && host.pitch!!.n==1}
        shut.clear()
        until("back") {other.pitch!!.live && other.pitch!!.n==1}
        assertEquals(KubbMode.SPEED,other.pitch!!.mode)
        assertEquals(Page.BOARD,other.page)
        assertEquals(host.session.variant.child("lanes").length(),other.session.variant.child("lanes").length())
    }

    @Test fun theEndIsThePitchs()=shared(PlayedPitch("speed","many")) {
        val a=player("a","Lucky Larch");a.openInvitation(code)
        until("host") {a.pitch?.canWrite==true && ModePitch.racers(a.pitch!!.doc).size==1}
        a.pitch!!.startRace {stamp()}
        until("start") {a.page==Page.BOARD && a.pitch!!.n==1 && a.session.ready}
        a.session.act(obj("type" to "resign","side" to a.pitch!!.playingSide))
        until("out") {acts().any {it.a.str("act")=="leave"}}
        // (nobody left to wait for: the pitch hurries the bots along)
        until("the end",60) {if(!over)skip(500);over && a.page==Page.END}
        assertTrue(frames("end").isEmpty())
        assertEquals(synchronized(this) {need().child("variant").str("winner")},a.session.variant.str("winner"))
    }

    /** King Race for five: a lane each, no bots, everybody in the same order at the end. */
    @Test fun fiveRaceForTheKing()=shared(PlayedPitch("speed","kingrace")) {
        val five=listOf("Plucky Pine","Brave Birch","Calm Cedar","Happy Hazel","Lively Linden").mapIndexed {i,name->
            player("p$i",name).also {it.openInvitation(code);until("in $i") {it.pitch?.live==true && ModePitch.racers(doc).size==i+1}}}
        val host=five.first()
        until("ready") {host.pitch!!.canWrite}
        host.pitch!!.startRace {stamp()}
        until("start") {five.all {it.page==Page.BOARD && it.pitch!!.n==1}}
        assertEquals(letters.take(5).toSet(),lanes.keySet().filterNot(lanes::isNull).toSet())
        assertEquals(5,five.map {it.pitch!!.playingSide}.toSet().size)
        assertTrue(five.all {it.session.variant.isCrowd})
        for(g in five.drop(1))g.session.act(obj("type" to "resign","side" to g.pitch!!.playingSide))
        until("four gone") {acts().count {it.a.str("act")=="leave"}==4}
        until("told") {five.all {g->letters.take(5).count {!g.session.variant.lane(it).isNull("out")}==4}}
    }

    @Test fun aRaceOfEightIsReadInLaneOrder() {
        assertEquals(listOf("a","b","c"),ModePitch.racers(obj("teams" to obj("A" to JSONArray(listOf("a","c")),"B" to JSONArray(listOf("b"))))))
        assertEquals(listOf("A","B","E"),ModePitch.sidesIn(obj("E" to 1,"B" to 1,"A" to 1,"note" to 1)))
    }

    /** Twelve lanes in a small window: whoever watches sees every one of them, the last in its gold. */
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun twelveLanesFitASmallWindow()=shared(PlayedPitch("speed","many")) {
        val people=(1..12).map {i->
            player("p$i","Plucky Pine").also {it.openInvitation(code);until("in $i") {it.pitch?.live==true && ModePitch.racers(doc).size==i}}}
        val fan=player("fan","Kind Kapok");fan.openInvitation(code,watch=true)
        until("ready") {fan.pitch?.live==true && people[0].pitch!!.canWrite}
        people[0].pitch!!.startRace {stamp()}
        until("start") {fan.page==Page.BOARD && fan.pitch!!.n==1}
        assertEquals(12,fan.session.variant.child("lanes").length())
        // the lanes' colours (Races.kt), the last lane's the gold
        val heads=listOf(0x3b82f6,0xf08a24,0x8b5cf6,0x12a5a0,0xe64f9c,0x8a5a3c,0x64748b,0x7dd3fc,0xd8b4fe,0xfda4af,0x1e3a8a,0xffd23f)
            .map {it or (0xff shl 24)}
        for((w,h) in listOf(900 to 600,1280 to 800)) {
            val scene=androidx.compose.ui.ImageComposeScene(w,h,androidx.compose.ui.unit.Density(1f)) {DesktopUI(fan)}
            val file=java.io.File("build/review/modes","TWELVE-$w.png").apply {parentFile.mkdirs()}
            try {
                var time=System.nanoTime()
                repeat(4) {scene.render(time.also {time+=100_000_000}).close()}
                scene.render(time).use {file.writeBytes(it.encodeToData()!!.bytes)}
            } finally {scene.close()}
            val image=javax.imageio.ImageIO.read(file)
            // one row crosses the coloured heads of all twelve tiles, each wide enough for its letters
            val most=(0 until h/3).maxOf {y->
                val seen=mutableSetOf<Int>();var run=0;var last=0
                for(x in 0 until w) {
                    val c=image.getRGB(x,y);run=if(c==last)run+1 else 1;last=c
                    if(run==12)seen+=c
                }
                heads.count {it in seen}
            }
            assertEquals(12,most,"$w by $h: the lanes to be seen")
        }
    }
}
