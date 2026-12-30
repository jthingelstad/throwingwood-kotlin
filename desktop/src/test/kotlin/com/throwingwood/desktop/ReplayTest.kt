package com.throwingwood.desktop

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.unit.Density
import com.throwingwood.app.*
import com.throwingwood.engine.*
import com.throwingwood.renderer.Session
import com.throwingwood.renderer.TimedThrow
import java.nio.file.Files
import javax.swing.SwingUtilities
import kotlinx.coroutines.*
import kotlin.test.*

/** The replay's own controls: PAUSE, NEXT THROW, BACK and its end (the web's src/replay/player.js). */
class ReplayTest {
    private fun rest(s:Session) {var n=0;while(s.busy && n++<4000)s.tick(.05);assertFalse(s.busy)}

    /** The throw to go: its swing starts by itself when the count ends, on the board's own clock from [from]. */
    private fun togo(s:Session,from:Double) {
        var now=from
        var n=0
        while(s.kind=="togo" && s.ready && s.stroke.phase==TimedThrow.Phase.THROW && n++<400) {now+=.05;s.togoStep(now);s.tick(.05)}
        assertNotEquals(TimedThrow.Phase.THROW,s.stroke.phase,"the count ends in a swing: ${s.kind} ready ${s.ready} shown ${s.togoShown} ${s.need}")
        s.tap(now+.7);s.tap(now+1.1);s.tap(now+1.2)
    }

    /** A paused replay is one still picture, but every turn and zoom of the camera shows at once. */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun aPausedReplayIsDrawnAgainForEachMoveOfTheCamera()=SwingUtilities.invokeAndWait {
        val dir=Files.createTempDirectory("tw-replay").toFile()
        try {
            Game(dir,null,false).use {g->
                val s=g.session
                s.open(Session.Mode.BACKYARD,g.backyard.options("Rowan").put("seed",41),"easy")
                g.page=Page.BOARD
                var n=0
                while(!(s.ready && s.kind=="togo") && n++<400)s.tick(.05)
                togo(s,100.0)
                rest(s)
                s.act(obj("type" to "resign","side" to "A"))
                s.open(Session.Mode.REPLAY,s.track)
                s.replayPause()
                val scene=ImageComposeScene(1100,760,Density(1f)) {DesktopUI(g)}
                try {
                    var time=System.nanoTime()
                    fun picture():List<Byte> {
                        repeat(4) {time+=50_000_000;scene.render(time).close()}
                        return scene.render(time).use {it.encodeToData()!!.bytes.toList()}
                    }
                    fun mouse(type:PointerEventType,x:Float,button:PointerButton?=null)=
                        scene.sendPointerEvent(type,Offset(x,350f),type=PointerType.Mouse,button=button,
                            buttons=PointerButtons(isPrimaryPressed=type!=PointerEventType.Release))
                    fun drag(from:Float) {
                        mouse(PointerEventType.Press,from,PointerButton.Primary)
                        for(i in 1..4)mouse(PointerEventType.Move,from+i*30)
                        mouse(PointerEventType.Release,from+120,PointerButton.Primary)
                    }
                    var was=picture()
                    assertEquals(was,picture(),"it stands still")
                    val moves=listOf<Pair<String,()->Unit>>("a drag" to {drag(300f)},"another drag" to {drag(300f)},
                        "the wheel" to {scene.sendPointerEvent(PointerEventType.Scroll,Offset(300f,350f),scrollDelta=Offset(0f,-4f),type=PointerType.Mouse)})
                    for((what,move) in moves) {
                        move()
                        val next=picture()
                        assertNotEquals(was,next,"$what shows")
                        was=next
                    }
                } finally {scene.close()}
            }
        } finally {dir.deleteRecursively()}
    }

    @Test fun theReplayStepsPausesAndEnds()=runBlocking {
        val dir=Files.createTempDirectory("tw-replay").toFile()
        try {
            withContext(Dispatchers.Main) {Game(dir,null,false).use {g->
                val s=g.session
                s.open(Session.Mode.BACKYARD,g.backyard.options("Rowan").put("seed",41),"easy")
                g.page=Page.BOARD
                var throws=0
                var n=0
                while(throws<8 && n++<20_000) {
                    if(s.ready && s.kind=="togo")togo(s,n*100.0)
                    else if(s.ready) {
                        s.tap(n*10.0);s.tap(n*10+.7);s.tap(n*10+1.1);s.tap(n*10+1.2)
                        throws++
                    }
                    s.tick(.05)
                    if(s.kind=="raise" && !s.busy)s.act(s.need.child("auto"))
                    if(s.kind=="punish" && !s.busy)s.act(s.need.child("auto"))
                }
                rest(s)
                s.act(obj("type" to "resign","side" to "A"))
                val t=s.track
                val all=t.items("log").count {it.child("a").str("type")=="throw"}
                assertTrue(all>=6,"$all throws")
                s.open(Session.Mode.REPLAY,t)
                assertEquals(all,s.replayed.optInt("throws"))
                s.replayPause()
                repeat(200) {s.tick(.05)}
                assertEquals(0,s.replayed.optInt("i"),"a paused replay stands still")
                // the throw for first plays as a throw does, and is not one of the match's
                if(t.items("log").first().child("a").str("type")=="togo") {s.replayNext();rest(s);repeat(100) {s.tick(.05)}}
                for(i in 1..3) {
                    s.replayNext()
                    assertTrue(s.busy,"throw $i plays")
                    rest(s)
                    repeat(100) {s.tick(.05)}
                    assertEquals(i,s.replayed.optInt("thrown"),"one throw and no more")
                }
                // paused in the middle of a throw: it goes to its end, and the next one plays
                s.replayPause()
                n=0
                while(!s.busy && n++<2000)s.tick(.05)
                repeat(6) {s.tick(.05)}
                assertTrue(s.busy)
                s.replayPause()
                if(s.replayed.optInt("thrown")==3)while(s.replayed.optInt("thrown")==3) {s.replayPause();s.tick(.05);s.replayPause()}
                val now=s.replayed.optInt("thrown")
                s.replayNext()
                assertTrue(s.busy,"the next throw plays")
                rest(s)
                assertEquals(now+1,s.replayed.optInt("thrown"))
                s.replayBack()
                assertTrue(s.replayed.optInt("thrown")<now)
                assertFalse(s.busy)
                s.replayPause()
                s.speed=4
                n=0
                while(!s.replayDone && n++<20_000)s.tick(.05)
                rest(s)
                s.replayEnds()
                assertEquals("over",s.kind)
                assertEquals(t.str("hash"),s.engine.call("hash").str("hash"))
            }}
        } finally {dir.deleteRecursively()}
    }

    /** RESIGN against the computer ends the match at once, whoever's turn it is, and in each turn's kind. */
    @Test fun aResignationAgainstTheComputerIsNotWatched()=runBlocking {
        val dir=Files.createTempDirectory("tw-resign").toFile()
        try {
            withContext(Dispatchers.Main) {Game(dir,null,false).use {g->
                val s=g.session
                val seen=mutableSetOf<String>()
                for(at in 1..9) {
                    s.open(Session.Mode.BACKYARD,g.backyard.options("Rowan").put("seed",41+at),"easy")
                    g.page=Page.BOARD
                    var n=0
                    var throws=0
                    while(n++<20_000) {
                        if(at%3==0 && s.isCpu && !s.busy && throws>1 || at%3==1 && s.busy && s.isCpu && throws>at/3 || at%3==2 && s.kind=="raise" && !s.busy)break
                        if(s.ready && s.kind=="togo") {togo(s,n*100.0);throws++}
                        else if(s.ready) {s.tap(n*10.0);s.tap(n*10+.7);s.tap(n*10+1.1);s.tap(n*10+1.2);throws++}
                        s.tick(.05)
                        if(s.kind in listOf("raise","punish") && !s.busy && at%3!=2)s.raise.auto()
                    }
                    seen+=s.kind+s.isCpu+s.busy
                    g.resign()
                    n=0
                    while(s.kind!="over" && n++<400)s.tick(.02)
                    assertEquals("over",s.kind,"game $at")
                    assertEquals("B",s.winner)
                    val t=s.track
                    val hash=t.str("hash")
                    s.open(Session.Mode.REPLAY,t)
                    s.speed=4
                    n=0
                    while((!s.replayDone || s.busy) && n++<40_000)s.tick(.05)
                    assertFalse(s.replayed.optBoolean("differs"),"what is kept plays again")
                    assertEquals(hash,s.engine.call("hash").str("hash"))
                }
                assertTrue(seen.size>=3,"$seen")
                // at the throw for first the baton is still thrown, and then it ends
                s.open(Session.Mode.BACKYARD,g.backyard.options("Rowan").put("seed",77),"easy")
                g.page=Page.BOARD
                assertEquals("togo",s.kind)
                g.resign()
                assertEquals("A",s.need.str("resignPending"))
                togo(s,1.0)
                var n=0
                while(s.kind!="over" && n++<400)s.tick(.05)
                assertEquals("over",s.kind)
            }}
        } finally {dir.deleteRecursively()}
    }

    /** A match carried on has its own bots, whatever was chosen for the next one since; so has its end. */
    @Test fun aMatchCarriedOnKeepsItsOwnBots()=SwingUtilities.invokeAndWait {
        val dir=Files.createTempDirectory("tw-bots").toFile()
        try {
            Game(dir,null,false).use {g->
                val s=g.session
                g.backyard=g.backyard.copy(a=listOf("pro"),b=listOf("club","beginner"))
                s.open(Session.Mode.BACKYARD,g.backyard.options("Rowan").put("seed",41),"easy")
                val kept=org.json.JSONObject(s.track.toString())
                val own=mapOf("A" to listOf("pro"),"B" to listOf("club","beginner"))
                assertEquals(own,s.bots)
                g.backyard=g.backyard.copy(a=List(5) {"pro"},b=List(6) {"pro"})
                s.open(Session.Mode.BACKYARD,kept,"easy")
                assertEquals(own,s.bots)
                // one against one, the bot's level is said another way
                g.backyard=g.backyard.copy(a=emptyList(),b=listOf("club"))
                s.open(Session.Mode.BACKYARD,g.backyard.options("Rowan").put("seed",41),"easy")
                val single=org.json.JSONObject(s.track.toString())
                g.backyard=g.backyard.copy(b=List(6) {"pro"})
                s.open(Session.Mode.BACKYARD,single,"easy")
                assertEquals(mapOf("A" to emptyList(),"B" to listOf("club")),s.bots)
                assertEquals("club",s.computer)
            }
        } finally {dir.deleteRecursively()}
    }
    /** A replay this app has no engine for leaves the player where they were. */
    @Test fun aReplayThatCannotBeShownChangesNothing()=SwingUtilities.invokeAndWait {
        val dir=Files.createTempDirectory("tw-old").toFile()
        try {
            Game(dir,null,false).use {g->
                g.session.open(Session.Mode.BACKYARD,g.backyard.options("Rowan").put("seed",41),"easy")
                g.page=Page.END
                assertFailsWith<NotCarried> {g.replayLocal(obj("engine" to "0.1.0","start" to "x"))}
                assertEquals(Page.END,g.page)
                assertEquals(Session.Mode.BACKYARD,g.session.mode)
            }
        } finally {dir.deleteRecursively()}
    }
}
