package com.throwingwood.pitch

import com.throwingwood.engine.Lua
import com.throwingwood.engine.objects
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * The pitch server's conformance fixtures (the web's backend/pitch-server/conformance,
 * vendored at the web commit `WEB` in scripts/vendor.py) replayed through [Pitch], with
 * no socket and no server: the rules are the fixtures' README, as the iPhone's
 * ConformanceTests read them.
 *
 * - The server's frames go in, in order; a `lost` one is not delivered, a `drop` or a
 *   `close` is the socket going as OkHttp reports it.
 * - Each frame this client sends must match the recorded one on the fields `check` lists.
 *   An `id` the client chose is its own, mapped to the recorded one from then on. What it
 *   sends after the last recorded frame is not judged: the recording ends there.
 * - `app` frames are this test standing in for the player (`act`, `set`, `me`). `client`
 *   and `game` frames must come from [Pitch] on its own: here the socket and the game
 *   layer above it (the web's sync.js, the iPhone's PitchController) are one class.
 * - The engine is a stand-in that takes every action and gives the hashes the fixture
 *   names: the moves are the engine's own tests', this is the wire alone.
 */
/** JSON values equal in structure (key order and number form aside). */
internal fun same(a: Any?, b: Any?): Boolean = when {
    (a==null || a==JSONObject.NULL) -> b==null || b==JSONObject.NULL
    a is JSONObject -> b is JSONObject && a.keys().asSequence().toSet()==b.keys().asSequence().toSet() &&
        a.keys().asSequence().all { same(a.opt(it),b.opt(it)) }
    a is JSONArray -> b is JSONArray && a.length()==b.length() && (0 until a.length()).all { same(a.opt(it),b.opt(it)) }
    a is Number -> b is Number && a.toDouble()==b.toDouble()
    else -> a==b
}

@OptIn(ExperimentalCoroutinesApi::class)
class ConformanceTest {
    private val names=javaClass.getResource("/conformance")!!.let { java.io.File(it.toURI()) }
        .list()!!.filter { it.endsWith(".json") }.map { it.removeSuffix(".json") }.sorted()

    /** A match the apps played among themselves, the pitch only passing it on: what older apps speak. This one's
     *  matches are played by the pitch, so its lost throws, refusals and rejoins are held on a pitch that plays
     *  them (desktop's PlayedPitch: DroppedThrowTest, ResignTest). */
    private fun relayed(name: String)=JSONObject(javaClass.getResource("/conformance/$name.json")!!.readText()).getJSONArray("frames")
        .let { a -> (0 until a.length()).any { a.getJSONObject(it).optJSONObject("frame")?.optString("t")=="start" } }

    @Test fun everyScenarioReplays() {
        assertTrue(names.size>=15)
        assertEquals(8,names.count { !relayed(it) })
        val failures=mutableListOf<String>()
        for (name in names.filterNot(::relayed)) {
            runCatching { replay(name) }.exceptionOrNull()?.let { failures+="$name: ${it.message}" }
        }
        assertTrue(failures.joinToString("\n"),failures.isEmpty())
    }

    /** Joined and dropped at once, again and again: each wait is longer than the last. One that held for as
     *  long as the longest wait starts them anew. */
    @Test fun aConnectionThatNeverHoldsIsTriedMoreSlowly() {
        val name=names.first {!relayed(it)}
        val steps=JSONObject(javaClass.getResource("/conformance/$name.json")!!.readText()).getJSONArray("frames")
        val joined=(0 until steps.length()).mapNotNull {steps.getJSONObject(it).optJSONObject("frame")}.first {it.optString("t")=="joined"}.toString()
        val scheduler=TestCoroutineScheduler()
        val job=Job()
        val api=Transport(Endpoints.debug,Memory(),"3.2.0")
        val pitch=Pitch(api,Stand(emptyList()),CoroutineScope(StandardTestDispatcher(scheduler)+job),"abcdefghjk",false,"Brave Birch","standard","",false)
        pitch.clock={scheduler.currentTime}
        val sockets=mutableListOf<Pair<Socket,WebSocketListener>>()
        pitch.open={_,listener->
            val socket=Socket(mutableListOf())
            sockets+=socket to listener
            listener.onOpen(socket,Response.Builder().request(socket.request()).protocol(Protocol.HTTP_1_1).code(101).message("").build())
            listener.onMessage(socket,joined)
            socket
        }
        pitch.connect()
        scheduler.runCurrent()
        fun back(): Long {
            val (socket,listener)=sockets.last()
            val from=scheduler.currentTime
            val count=sockets.size
            assertTrue(pitch.connected)
            listener.onFailure(socket,IOException("dropped"),null)
            while(sockets.size==count && scheduler.currentTime-from<20_000) {scheduler.advanceTimeBy(50);scheduler.runCurrent()}
            return scheduler.currentTime-from
        }
        val waits=List(5) {back()}
        assertTrue("$waits",waits.last()>5000)
        scheduler.advanceTimeBy(Tunes.RETRY_MAX_MS)
        scheduler.runCurrent()
        assertTrue(back()<1000)
        pitch.leave()
        job.cancel()
    }

    private class Memory: Credentials {
        val map=mutableMapOf<String,String>()
        override fun read(key: String)=map[key]
        override fun put(key: String, value: String?) { if (value==null) map.remove(key) else map[key]=value }
    }

    private class Socket(val out: MutableList<JSONObject>): WebSocket {
        var gone=false
        override fun request()=Request.Builder().url("http://127.0.0.1/ws").build()
        override fun queueSize()=0L
        override fun send(text: String): Boolean { if (gone) return false; out+=JSONObject(text); return true }
        override fun send(bytes: ByteString)=false
        override fun close(code: Int, reason: String?): Boolean { gone=true; return true }
        override fun cancel() { gone=true }
    }

    /** The engine, as far as the wire needs it: every action taken, the fixture's hashes. */
    private class Stand(val hashes: List<Pair<JSONObject,String>>): Lua {
        override val version="3.2.0"
        var hash=""
        var nextDoc: JSONObject?=null
        var lastCtx: JSONObject?=null
        /** A member whose actions stand only while it is host (the engine's senderMay). */
        var hostActs: String?=null
        var need=JSONObject().put("kind","throw")
        override fun call(method: String, argument: JSONObject?): JSONObject {
            val value: Any? = when (method) {
                "pitch.announce" -> JSONObject()
                "pitch.mayAct" -> true
                "pitch.controlFor" -> JSONObject().put("sides",JSONArray()).put("cpu",false)
                "pitch.lobbyOf" -> JSONObject()
                "need" -> return need
                "hash" -> return JSONObject().put("hash",hash)
                "names.check" -> return JSONObject().put("allowed",true).put("names",JSONArray())
                "applyFrom" -> {
                    val a=argument!!.getJSONObject("a")
                    lastCtx=argument.optJSONObject("ctx")
                    val host=lastCtx?.opt("host")
                    val hosts=if (host is JSONArray) (0 until host.length()).map { host.get(it) } else listOf(host)
                    if (argument.optString("from")==hostActs && hostActs !in hosts)
                        return JSONObject().put("ok",false).put("why","a throw for the other side")
                    hash=hashes.firstOrNull { same(it.first,a) }?.second ?: return JSONObject().put("ok",false)
                    return JSONObject().put("ok",true)
                }
                "rebuild" -> {
                    hash=argument!!.getJSONObject("head").optString("h")
                    return JSONObject().put("ok",true).put("hash",hash)
                }
                "setControl","setView" -> return JSONObject()
                else -> if (method.startsWith("pitch.") && nextDoc!=null) nextDoc.also { nextDoc=null }
                    else error("the stand-in engine has no $method")
            }
            return JSONObject().put("value",value)
        }
    }

    private fun JSONObject.list(key: String)=optJSONArray(key)?.let { a -> (0 until a.length()).map { a.get(it) } }.orEmpty()

    private fun replay(name: String) {
        val d=JSONObject(javaClass.getResource("/conformance/$name.json")!!.readText())
        val you=d.getString("you")
        val mine=d.getJSONArray("frames").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.filter { it.optString("conn")==you }
        val all=d.getJSONArray("frames").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
        // The fixture's host builds START and READY in the web UI. Install the
        // identical server start broadcast, then exercise our real setThrow.
        val steps=if (name!="throw-locked") mine else mine.mapNotNull { step ->
            val frame=step.getJSONObject("frame")
            when {
                frame.getString("t")=="start" -> all.single { it.optString("dir")=="server->client" &&
                    it.getJSONObject("frame").optString("t")=="start" && it.optString("conn")=="bob" }
                frame.optString("re")=="start" && frame.optString("t")=="ok" -> null
                frame.getString("t")=="me" -> JSONObject(step.toString()).also {
                    it.getJSONObject("frame").getJSONObject("me").remove("ready")
                }
                else -> step
            }
        }
        // every action the fixture shows, with the hash after it
        val hashes=all.mapNotNull { it.optJSONObject("frame") }.flatMap { f ->
            listOfNotNull(f.takeIf { it.optString("t")=="act" })+
                f.optJSONObject("match")?.optJSONArray("acts")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty()+
                (if (f.optString("t")=="log") f.getJSONArray("acts").let { a -> (0 until a.length()).map { a.getJSONObject(it) } } else emptyList())
        }.filter { it.has("a") }.map { it.getJSONObject("a") to it.getString("h") }

        val firstJoin=steps.first().getJSONObject("frame")
        check(firstJoin.getString("t")=="join")
        val role=firstJoin.optString("role","player")
        val code=d.getString("pitch")
        val vault=Memory()
        val memberKey="pitch.$code.$role"
        vault.put(memberKey,firstJoin.getString("member"))
        firstJoin.optString("key").takeIf { it.isNotEmpty() }?.let { vault.put("$memberKey.key",it) }

        val scheduler=TestCoroutineScheduler()
        val scope=CoroutineScope(StandardTestDispatcher(scheduler)+Job())
        val engine=Stand(hashes)
        val api=Transport(Endpoints.debug,vault,"3.2.0")
        val pitch=Pitch(api,engine,scope,code,role=="observer",firstJoin.getJSONObject("me").optString("name"),"standard","",false)
        val out=mutableListOf<JSONObject>()
        val sockets=mutableListOf<Pair<Socket,WebSocketListener>>()
        pitch.open={ _,listener ->
            val socket=Socket(out)
            sockets+=socket to listener
            listener.onOpen(socket,Response.Builder().request(socket.request()).protocol(Protocol.HTTP_1_1).code(101).message("").build())
            socket
        }
        val ids=mutableMapOf<String,String>()
        fun mapped(id: String)=ids[id] ?: id
        var read=0
        val done=mutableSetOf<Int>()
        fun app(i: Int) {
            if (!done.add(i)) return
            val f=steps[i].getJSONObject("frame")
            when (f.getString("t")) {
                "act" -> { engine.hash=f.getString("h"); pitch.act(f.getJSONObject("a"),f.getString("h")) }
                "set" -> { engine.nextDoc=f.getJSONObject("doc"); pitch.edit("set",JSONObject()) }
                "me" -> pitch.setThrow(f.getJSONObject("me").optString("throw","standard"))
                else -> fail("an app ${f.getString("t")} is not played by this test")
            }
        }

        pitch.connect()
        scheduler.runCurrent()
        for ((i,step) in steps.withIndex()) {
            val socket=sockets.lastOrNull()
            when {
                step.optString("event")=="drop" -> {
                    socket!!.first.gone=true
                    socket.second.onFailure(socket.first,IOException("dropped"),null)
                    scheduler.runCurrent()
                }
                step.has("close") -> {
                    val c=step.getJSONObject("close")
                    socket!!.second.onClosed(socket.first,c.getInt("code"),c.optString("reason"))
                    scheduler.runCurrent()
                }
                step.optString("dir")=="client->server" -> {
                    if (step.optString("cause")=="app") app(i)
                    var waited=0L
                    while (out.size<=read && waited<60_000) { scheduler.advanceTimeBy(100); scheduler.runCurrent(); waited+=100 }
                    val want=step.getJSONObject("frame")
                    assertTrue("step $i: no ${want.getString("t")} was sent",out.size>read)
                    val got=out[read++]
                    // the id of a write is the client's own (README "The form"), checked or not
                    if (want.has("id") && got.has("id") && want.getString("id") !in ids) ids[want.getString("id")]=got.getString("id")
                    for (k in step.getJSONArray("check").let { a -> (0 until a.length()).map { a.getString(it) } }) {
                        if (k=="id") {
                            val mine=got.optString("id")
                            if (want.getString("id") in ids) assertEquals("step $i id",ids[want.getString("id")],mine)
                            else ids[want.getString("id")]=mine
                        } else assertTrue("step $i ${want.getString("t")}.$k: sent ${got.opt(k)}, the fixture has ${want.opt(k)}",
                            same(want.opt(k),got.opt(k)))
                    }
                }
                step.optString("dir")=="server->client" -> {
                    if (step.optBoolean("lost")) continue
                    val f=JSONObject(step.getJSONObject("frame").toString())
                    if (f.has("id")) f.put("id",mapped(f.getString("id")))
                    socket!!.second.onMessage(socket.first,f.toString())
                    // an action the player sent before this one came in (the fixture's note says so)
                    val next=steps.getOrNull(i+1)
                    if (next?.optString("cause")=="app" && next.optString("note").contains("before this client applied")) app(i+1)
                    scheduler.runCurrent()
                }
            }
        }
        scheduler.runCurrent()

        val e=d.getJSONObject("expect")
        val first=firstJoin.getString("member")
        e.optJSONObject("throw")?.let { expected ->
            assertEquals(expected.getString("asked"),out.last { it.optString("t")=="me" }
                .getJSONObject("me").getString("throw"))
            val kept=pitch.members.objects().single { it.getString("id")==first }.getJSONObject("me")
            assertEquals(expected.getString("kept"),kept.getString("throw"))
        }
        if (e.has("joined")) assertEquals("joined",e.getBoolean("joined"),pitch.connected)
        when (e.optString("member")) {
            "kept" -> assertEquals("member",first,pitch.you)
            "new" -> assertTrue("a new member",pitch.you!=first)
        }
        if (e.optBoolean("keyKept")) {
            val key=steps.map { it.optJSONObject("frame") }.lastOrNull { it?.optString("t")=="joined" }!!.getString("key")
            assertEquals("key",key,vault.read("$memberKey.key"))
        }
        if (e.has("host")) assertEquals("host",e.getString("host"),pitch.host)
        if (e.has("s")) assertEquals("s",e.getInt("s"),pitch.serial)
        e.optJSONObject("head")?.let { h ->
            assertEquals("head n",h.getInt("n"),pitch.n)
            assertEquals("head seq",h.getInt("seq"),pitch.seq)
            assertEquals("head h",h.getString("h"),engine.hash)
        }
        if (e.has("outbox")) assertEquals("outbox",e.list("outbox").map { mapped(it as String) },pitch.outbox)
        e.optJSONObject("refused")?.let { r ->
            assertEquals("refused id",mapped(r.getString("id")),pitch.refused?.optString("id"))
            assertEquals("refused why",r.getString("why"),pitch.refused?.optString("why"))
        }
        if (e.has("resyncs")) assertEquals("resyncs",e.getInt("resyncs"),out.count { it.optString("t")=="resync" })
        e.optJSONObject("write")?.let { w ->
            assertEquals("write landed",w.getBoolean("landed"),pitch.lastWrite?.optBoolean("landed"))
            if (w.has("error")) assertEquals("write error",w.getString("error"),pitch.lastWrite?.optString("error"))
        }
        if (e.has("final")) {
            assertEquals("final",e.getString("final"),pitch.ended?.optString("code"))
            if (e.has("why")) assertEquals("why",e.getString("why"),pitch.ended?.optString("why"))
        }
        if (e.has("reconnects")) {
            val before=sockets.size
            scheduler.advanceTimeBy(120_000); scheduler.runCurrent()
            assertEquals("reconnects",e.getBoolean("reconnects"),sockets.size>before)
        }
    }
}
