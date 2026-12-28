package com.throwingwood.desktop

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.*
import java.awt.Canvas
import java.awt.event.MouseEvent
import com.throwingwood.app.*
import com.throwingwood.engine.*
import com.throwingwood.pitch.*
import com.throwingwood.renderer.stamp
import kotlinx.coroutines.*
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.nio.file.Files
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class BaseballPitchTest {
    private suspend fun picture(game:Game,name:String,clicks:List<Offset> = emptyList(),afterOpen:suspend ()->Unit={}) {
        val scene=ImageComposeScene(1120,760,Density(1f)) { DesktopUI(game) }
        var time=System.nanoTime()
        try {
            repeat(5) { i ->
                if(i==2)afterOpen()
                time+=100_000_000
                scene.render(time).use { image ->
                    if(i==4) java.io.File("build/review/baseball-pitch","$name.png").apply {
                        parentFile.mkdirs()
                        writeBytes(image.encodeToData()!!.bytes)
                        if(game.page==Page.LOBBY || game.page==Page.END)assertModeGround(this,KubbMode.BASEBALL)
                    }
                }
            }
            for(point in clicks) {
                val event=MouseEvent(Canvas(),MouseEvent.MOUSE_PRESSED,System.currentTimeMillis(),
                    MouseEvent.BUTTON1_DOWN_MASK,point.x.toInt(),point.y.toInt(),1,false,MouseEvent.BUTTON1)
                scene.sendPointerEvent(PointerEventType.Press,point,type=PointerType.Mouse,
                    button=PointerButton.Primary,nativeEvent=event)
                scene.sendPointerEvent(PointerEventType.Release,point,type=PointerType.Mouse,button=PointerButton.Primary)
                time+=100_000_000
                scene.render(time).close()
            }
        } finally {scene.close()}
    }

    @Test fun modeBoundariesAndLinkParsing() {
        assertEquals("abcdefgh", invitationCode("  ABCDEFGH "))
        assertEquals("abcdefgh", invitationCode("http://127.0.0.1:4322/p/abcdefgh?variant=baseball"))
        assertEquals("abcdefgh",invitationCode("/p/abcdefgh?variant=speed"))
        assertEquals("abcdefgh",invitationCode("/p/abcdefgh?variant=speed&game=many"))
        assertNull(invitationCode("../x?abcdefgh"))
        val started=listOf("options","variant").map {assertNotNull(ModePitch.startRefused(it))}
        assertEquals(ModePitch.PAUSED,started.last())
        assertEquals("",ModePitch.startRefused("away")) // the lobby shows who is there; never the bare code
        assertNull(ModePitch.startRefused("stale"))
        assertTrue(started.first().startsWith("Update the app")) // an app has nothing to reload
        for(key in listOf(ModePitch.NO_CARD,ModePitch.UPDATE)+started)for(language in LanguagePreference.choices.filter {it!="en"})
            assertNotEquals(key,Phrases(language)(key))
    }

    @Test fun sealedLinksStillResolveWithoutAPitchRecord() {
        val dir=Files.createTempDirectory("sealed-link").toFile()
        val server=MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"),0)
        val http="http://127.0.0.1:${server.port}"
        val endpoints=Endpoints(http,http.replace("http","ws"),http,true)
        val code="abcdefgh"
        fun missing()=MockResponse().setResponseCode(404).setBody("""{"error":"no-pitch"}""")
        server.enqueue(missing())
        server.enqueue(MockResponse().setBody("""{"sealed":true,"replay":{"start":"solo"}}"""))
        server.enqueue(missing())
        server.enqueue(MockResponse().setResponseCode(403))
        try {
            runBlocking(Dispatchers.Main) {
                Game(dir,endpoints,carried=EngineCatalog()).use {g->
                    val result=assertIs<SharedLink.Replay>(g.stagedLink(code,requiresBaseball=false))
                    assertEquals("solo",result.data.str("start"))
                    assertEquals("/api/pitch/$code?variant=any",server.takeRequest().path)
                    assertEquals("/api/replay?pitch=$code",server.takeRequest().path)
                    assertEquals(404,assertFailsWith<Refusal> { g.stagedLink(code,requiresBaseball=true) }.status)
                    assertEquals(403,assertFailsWith<Refusal> { g.stagedLink(code,requiresBaseball=false) }.status)
                    assertEquals(4,server.requestCount)
                    repeat(2){ server.takeRequest() }
                    server.enqueue(MockResponse().setBody("""{"variant":"speed","replay":null}"""))
                    assertEquals("speed",g.api.replay(code,7,"speed").str("variant"))
                    assertEquals("/api/replay?pitch=$code&n=7&variant=speed",server.takeRequest().path)
                    assertFailsWith<IllegalArgumentException> {g.api.replay(code,7,"speed&variant=any")}
                }
            }
        } finally { server.shutdown();dir.deleteRecursively() }
    }

    @Test fun aModesPitchIsFoundByItsTag() {
        val dir=Files.createTempDirectory("mode-tag").toFile()
        val server=MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"),0)
        val http="http://127.0.0.1:${server.port}"
        server.enqueue(MockResponse().setBody("""{"kind":"pitch","tag":"PLAY2345","pitch":{"variant":"power","scene":"forge","mode":"invite"}}"""))
        try {
            runBlocking(Dispatchers.Main) {
                Game(dir,Endpoints(http,http.replace("http","ws"),http,true),carried=EngineCatalog()).use {g->
                    assertEquals("power",g.tagRecord("PLAY2345").child("pitch").str("variant"))
                    val asked=server.takeRequest()
                    assertEquals("/api/tag/PLAY2345?variant=any",asked.path)
                    assertEquals("4.1",asked.getHeader("x-throwing-wood-modes"))
                }
            }
        } finally { server.shutdown();dir.deleteRecursively() }
    }

    @Test fun invitesNameTheModeAsTheMenuDoes() {
        val dir=Files.createTempDirectory("mode-invite").toFile()
        try {
            runBlocking(Dispatchers.Main) {
                Game(dir,Endpoints("http://127.0.0.1:9","ws://127.0.0.1:9","http://127.0.0.1:9",true),carried=EngineCatalog()).use {g->
                    g.setAccount(obj("id" to "a","card" to obj("name" to "Rapid Redwood")))
                    g.join("abcdefgh",invite=ModePitch("a",KubbMode.POWER))
                    assertTrue("Power Kubb · Preview" in g.baseballInvite("abcdefgh"),g.baseballInvite("abcdefgh"))
                    g.join("abcdefgh",invite=ModePitch("a",KubbMode.SPEED))
                    assertTrue("King Race" in g.baseballInvite("abcdefgh"))
                }
            }
        } finally { dir.deleteRecursively() }
    }

    /** The words come from the refusal's code and why, never from the server's English. */
    @Test fun aRefusedJoinSaysWhy() {
        val dir=Files.createTempDirectory("mode-refused").toFile()
        PublicModes(dir).update(obj("engine" to "4.1","disabled" to JSONArray(listOf("power"))))
        val server=MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"),0)
        val http="http://127.0.0.1:${server.port}"
        val why=java.util.concurrent.atomic.AtomicReference("")
        val socket=object:WebSocketListener() {
            override fun onMessage(webSocket:WebSocket,text:String) {
                if(JSONObject(text).str("t")=="join")webSocket.send(obj("t" to "error","re" to "join","code" to "variant",
                    "why" to why.get(),"variant" to "power","message" to "The server's English.").toString())
            }
            override fun onClosing(webSocket:WebSocket,code:Int,reason:String) { webSocket.close(1000,null) }
        }
        server.dispatcher=object:Dispatcher() {
            override fun dispatch(request:RecordedRequest)=when(request.path) {
                "/api/account/card-token" -> MockResponse().setBody("""{"card":"local"}""")
                "/ws?pitch=abcdefgh" -> MockResponse().withWebSocketUpgrade(socket)
                else -> MockResponse().setBody("{}")
            }
        }
        val credentials=object:Credentials {
            override fun read(key:String)=if(key=="account")"tw_session=local" else null
            override fun put(key:String,value:String?)=Unit
        }
        try {
            runBlocking(Dispatchers.Main) {
                Game(dir,Endpoints(http,http.replace("http","ws"),http,true),carried=EngineCatalog(),localCredentials=credentials).use {g->
                    g.setAccount(obj("id" to "a","card" to obj("name" to "Rapid Redwood")))
                    // paused: no new pitch, and a link still asks the pitch server, which knows the seats
                    val record=obj("code" to "abcdefgh","variant" to "power","scene" to "forge","mode" to "invite")
                    g.enterBaseball(record,make=true,mode=KubbMode.POWER)
                    assertEquals(ModePitch.PAUSED,g.error)
                    assertNull(g.pitch)
                    g.error=""
                    for((reason,words) in listOf("account" to ModePitch.PAUSED,"card" to ModePitch.NO_CARD,"other" to ModePitch.UPDATE)) {
                        why.set(reason)
                        g.enterBaseball(record,mode=KubbMode.POWER)
                        withTimeout(10000) {while(g.pitch?.stopped!=true)delay(15)}
                        assertEquals(words,g.pitch!!.status,reason)
                    }
                }
            }
        } finally { server.shutdown();dir.deleteRecursively() }
    }

    /** No match logic in the relay. The host builds the start and three isolated
     * engines independently verify every action against the sender's hash. */
    /** Baseball from the seats to a second game: the throw for first on one count, the same board everywhere, a
     *  watcher who only watches, a start the pitch refuses, and the whole of it in three languages. */
    @Test fun seatObserveThrowAndRematch() {
        val p=PlayedPitch("baseball") {request->when(request.path) {
            "/versions.json" -> MockResponse().setBody("""{"schema":1,"social":{"badges":true,"emotes":true}}""")
            "/api/account/emotes" -> MockResponse().setBody("""{"owned":["wave-1","wave-2"],"fav":["wave-2"]}""")
            "/art/emotes/catalog.json" -> MockResponse().setBody(obj("schemaVersion" to 1,
                "catalogRevision" to "sample","emotes" to JSONArray((1..2).map {
                    obj("id" to "wave-$it","n" to it,"tier" to "club","defaultAvailable" to false,
                        "name" to "Wave $it","asset" to "$it.png","still" to "still-$it.png",
                        "byteLength" to 100,"sha256" to "a".repeat(64),"revision" to "a")
                })).toString())
            else -> null
        }}
        try {
            runBlocking(Dispatchers.Main) {
                val a=p.player("a","Rapid Redwood");a.openInvitation(p.code)
                p.until("a seat") {a.pitch?.canWrite==true && a.pitch!!.mySeat()=="A"}
                a.pitch!!.edit("setOptions",ModePitch.options(9))
                p.until("nine innings") {a.pitch!!.canWrite && p.doc.child("variantOptions").optInt("innings")==9}
                val fan=p.player("fan","Kind Kapok");fan.language.deviceChanged(listOf("de"))
                fan.openInvitation(p.code,watch=true)
                p.until("watching") {fan.pitch?.live==true}
                val b=p.player("b","Early Elder");b.language.deviceChanged(listOf("sv"))
                b.openInvitation(p.code)
                p.until("two seats") {b.pitch?.canWrite==true && b.pitch!!.mySeat()=="B" && a.pitch!!.canWrite && p.doc.child("teams").strings("B").size==1}
                for(why in listOf("variant","options","away")) {
                    p.refuseStart=why
                    a.pitch!!.start(stamp())
                    p.until("refused $why") {a.pitch!!.status==ModePitch.startRefused(why)}
                    assertEquals(Page.LOBBY,a.page)
                    assertTrue(a.pitch!!.live && !a.pitch!!.stopped && a.pitch!!.n==0)
                }
                a.pitch!!.start(stamp())
                val games=listOf(a,b,fan)
                p.until("start") {games.all {it.page==Page.BOARD && it.pitch?.live==true}}
                assertEquals("",a.pitch!!.status)
                assertEquals(listOf("A","B",null),games.map {it.pitch!!.playingSide})
                val hellos=p.frames("join")
                assertEquals(3,hellos.size)
                for(hello in hellos) {
                    assertTrue(hello.str("card") in listOf("a","b","fan"))
                    assertEquals(3,hello.optInt("rev"))
                    assertEquals("any",hello.str("variant"))
                    assertEquals(hello.str("role")=="player",hello.optBoolean("create"))
                    assertEquals("4.3.4+engines",hello.child("me").str("engine"))
                }
                assertEquals("4.3.4",p.frames("start").last().child("meta").str("version"))
                fun agree() {
                    assertEquals(setOf(p.hash),games.map {it.session.engine.call("hash").str("hash")}.toSet())
                    assertFalse(fan.pitch!!.canWrite || fan.session.local)
                }
                agree()
                picture(a,"opening")

                // emotes: a player's and a watcher's, each on everybody's screen
                p.until("emotes") {games.all {it.showEmotes && it.known.size==2 && "wave-1" in it.owned}}
                a.sendEmote("wave-2")
                p.until("a player's") {fan.bubble?.id=="wave-2" && b.bubble?.role=="opponent"}
                fan.sendEmote("wave-1")
                p.until("a watcher's") {games.all {it.bubble?.role=="spectator" && it.bubble?.id=="wave-1"}}

                var clock=10.0
                suspend fun lag() {
                    // a legal throw-off may tie: then both throw again
                    for(round in 0..5) {
                        p.until("both may throw") {a.session.ready && b.session.ready}
                        for((i,g) in listOf(a,b).withIndex()) {
                            val dial=g.session.state.child("dial").child("timing")
                            val back=dial.num("back");val power=clock+back/dial.num("descent")
                            g.pressed(clock);g.pressed(power)
                            g.pressed(power+(back+if(i==0)dial.num("stop") else 5.0+round*2.0)/dial.num("sweep"))
                            clock+=10.0
                        }
                        p.until("both have thrown") {games.all {it.pitch!!.seq>=2*(round+1) && it.pitch!!.live && !it.session.busy && it.pitch!!.togo?.held.isNullOrEmpty()}}
                        agree()
                        if(games.all {it.session.kind=="variant"})return
                        assertTrue(games.all {it.session.kind=="togo"})
                    }
                    fail("the throw for first stayed tied")
                }
                lag()
                games.single {it.session.local}.session.act(obj("type" to "variant","act" to "choose","bat" to "last"))
                p.until("order") {games.all {it.pitch!!.live && !it.session.busy && it.session.kind=="throw"}}
                agree()
                val actor=games.single {it.session.local}
                picture(actor,"batting")
                assertTrue(actor.session.usesHand)
                actor.resign()
                p.until("finish") {games.all {it.page==Page.END && it.pitch!!.live}}
                agree()
                picture(fan,"final")
                assertEquals(listOf(KubbMode.KUBB,KubbMode.POWER,KubbMode.SPEED,KubbMode.MANY),a.transferChoices(a.pitch!!))
                assertTrue(b.transferChoices(b.pitch!!).isEmpty())
                assertTrue(fan.transferChoices(fan.pitch!!).isEmpty())
                // anybody who played may ask for another
                b.baseballAgain()
                p.until("again") {games.all {it.page==Page.BOARD && it.pitch!!.n==2}}
                assertEquals(9,b.session.need.child("variant").optInt("innings"))
                agree()
            }
        } finally {runBlocking(Dispatchers.Main) {p.close()}}
    }

    /** One pitch, any game: the host picks, and everybody there comes along, those who watch too. */
    @Test fun everybodyPlaysSomethingElse() {
        val p=PlayedPitch("baseball")
        try {
            runBlocking(Dispatchers.Main) {
                val a=p.player("a","Rapid Redwood");a.openInvitation(p.code)
                p.until("host") {a.pitch?.canWrite==true && a.pitch!!.mySeat()!=null}
                val b=p.player("b","Early Elder");b.openInvitation(p.code)
                p.until("friend") {b.pitch?.canWrite==true && b.pitch!!.mySeat()!=null}
                val fan=p.player("fan","Kind Kapok");fan.openInvitation(p.code,watch=true)
                p.until("watcher") {fan.pitch?.live==true}
                val games=listOf(a,b,fan)
                for((i,mode) in listOf(KubbMode.POWER,KubbMode.SPEED,KubbMode.MANY,KubbMode.KUBB,KubbMode.BASEBALL).withIndex()) {
                    assertFalse(b.pitch!!.playNext(mode),"only the host picks")
                    p.until("writable for $mode") {a.pitch!!.canWrite}
                    assertTrue(a.pitch!!.playNext(mode))
                    p.until("everybody in $mode") {games.all {it.pitch!!.mode==mode && it.page==Page.LOBBY && it.pitch!!.live}}
                    if(mode==KubbMode.KUBB)continue
                    p.until("places in $mode") {(if(mode==KubbMode.SPEED || mode==KubbMode.MANY)ModePitch.racers(p.doc).size==2
                        else listOf("A","B").all {side->p.doc.child("teams").strings(side).size==1}) && a.pitch!!.canWrite}
                    if(a.pitch!!.race)a.pitch!!.startRace {stamp()} else a.pitch!!.start(stamp())
                    p.until("$mode starts") {games.all {it.page==Page.BOARD && it.pitch!!.n>i-1 && it.pitch!!.n==p.n && it.pitch!!.live}}
                    assertNull(fan.pitch!!.playingSide)
                    if(mode==KubbMode.BASEBALL)p.until("one count for both throws to go") {
                        games.all {it.session.need.optJSONObject("together")!=null && it.pitch!!.togo?.left!=null}}
                    synchronized(p) {p.givesUp("A")}
                    if(!p.over)p.givesUp("B")
                    awaitEnd(p,games,mode)
                }
                assertEquals(setOf(p.code),games.map {it.pitch!!.code}.toSet())
            }
        } finally {runBlocking(Dispatchers.Main) {p.close()}}
    }
    private suspend fun awaitEnd(p:PlayedPitch,games:List<Game>,mode:KubbMode) =
        p.until("$mode ends",60) {if(!p.over)p.skip(300);p.over && games.all {it.page==Page.END && it.pitch!!.live}}
}
private fun Pitch.mySeat()=ModePitch.sidesIn(doc.child("teams")).find {you in doc.child("teams").strings(it)}
