package com.throwingwood.desktop

import com.throwingwood.app.*
import com.throwingwood.engine.*
import com.throwingwood.pitch.*
import com.throwingwood.renderer.*
import kotlinx.coroutines.delay
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.math.ceil

private fun list(items:Iterable<Any?>)=JSONArray(items.toList())
private fun JSONObject.copy()=JSONObject(toString())

/** The match a pitch plays itself (the web's backend/pitch-server/game.ts): the real engine, which checks and
 *  plays every person's action and throws for the bots. [PlayedPitch] says who may send what and tells everyone. */
private class ServerGame(snap:String,at:Long,now:Long):AutoCloseable {
    class Played(val a:JSONObject,val lane:String?=null,val told:JSONObject=obj())
    class Answer(val ok:Boolean,val refused:String="",val why:String="",val acts:List<Played> =emptyList(),val lane:String="",val state:JSONObject?=null)

    private val catalog=EngineCatalog()
    val engine=catalog.engine()
    val race=JSONObject(snap).child("opts").str("variant")=="speed"
    private val go=at+if(race)3000 else 0
    var over=false;private set
    private var due:Long?=null

    init {
        check(engine.call("checkStart",obj("start" to snap)).optBoolean("ok")) {"not a match's start"}
        engine.call("restore",obj("snap" to snap))
        over=need().str("kind")=="over"
        if(race) {engine.call("setControl",obj("server" to true));due=now.takeIf {!over}}
        else {seat();due=now.takeIf {bots()}}
    }
    private fun seat() {engine.call("setControl",obj("sides" to JSONArray(),"cpu" to true))}
    fun need()=engine.call("need")
    fun hash()=engine.call("hash").str("hash")
    private fun bots()=need().let {it.optBoolean("cpu") && it.str("kind") !in listOf("over","togo")}
    /** The throw to go both sides swing at once: its round, who is to throw, and the count before it. */
    fun togo()=need().takeIf {it.str("kind")=="togo" && it.has("together")}?.let {
        Triple(it.optInt("round"),it.getJSONArray("owe").let {o->(0 until o.length()).map(o::getString)},it.child("together").optLong("count"))}
    fun again(a:JSONObject) {check(engine.call("apply",a).optBoolean("ok",true)) {"not taken again"}}
    fun rewind(snap:String,acts:List<JSONObject>) {engine.call("restore",obj("snap" to snap));seat();acts.forEach(::again)}
    private fun moved(now:Long) {over=need().str("kind")=="over";due=now.takeIf {!over && bots()}}
    private fun raced(out:JSONObject):Answer {
        over=out.optBoolean("over")
        due=if(over || !out.has("next"))null else go+ceil(out.num("next")).toLong()
        return Answer(out.optBoolean("ok",true),out.str("refused"),out.str("why"),out.items("acts").map {x->
            Played(x.getJSONObject("a"),x.str("lane"),x.copy().apply {remove("a");remove("lane")})},out.str("lane"),out.optJSONObject("state"))
    }
    /** A person's action. [host]: who may throw for somebody who has gone. */
    fun act(a:JSONObject,from:String,host:String?,players:JSONObject?,now:Long):Answer {
        val resigns=a.str("type")=="resign" || a.str("act")=="leave"
        if(race)return raced(engine.call("serveAct",obj("a" to a,"from" to from,"ctx" to obj("host" to "-"),
            "now" to if(resigns)maxOf(0,now-go) else now-go)))
        if(!resigns && bots())return Answer(false,"computer")
        val out=engine.call("applyFrom",obj("a" to a,"from" to from,"ctx" to obj("host" to (host ?: "-"),"players" to players),"check" to true,"recording" to false))
        if(!out.optBoolean("ok",true))return Answer(false,out.str("refused"),out.str("why"))
        moved(now)
        return Answer(true,acts=listOf(Played(a)))
    }
    /** What is due by itself: the bot's next throw, or all a race has had happen in it. */
    fun serve(now:Long):List<Played> {
        if(over || now<(due ?: return emptyList()))return emptyList()
        if(race)return raced(engine.call("serve",obj("now" to now-go))).acts
        val steps=engine.call("cpuPlay",obj("most" to 1,"recordings" to false)).items("steps").map {Played(it.getJSONObject("a"))}
        moved(now)
        return steps
    }
    fun gone(lane:String,now:Long)=raced(engine.call("serveGone",obj("lane" to lane,"now" to now-go))).acts
    fun giveUp(side:String,now:Long):List<Played> {
        val a=obj("type" to "resign","side" to side)
        // a mode ends at once, whoever is up
        if(need().child("variant").length()>0)a.put("now",true)
        again(a);moved(now)
        return listOf(Played(a))
    }
    override fun close()=catalog.close()
}

/**
 * A pitch on this machine that plays the match itself, as the live one does (PROTOCOL.md 5c, the web's core.ts):
 * the api's few answers, the socket, and the players who come. What no test here needs is left out.
 */
class PlayedPitch(variant:String="kubb",game:String?=null,val code:String="abcdefgh",
    private val api:(RecordedRequest)->MockResponse?={null}):AutoCloseable {
    class Member(val id:String,val role:String,val me:JSONObject,val joined:Long) {
        var ws:WebSocket?=null;var since=0L;var card:JSONObject?=null;var any=false
        val key="key-$id"
    }
    class Act(val frame:JSONObject) {val id get()=frame.str("id");val seq get()=frame.optInt("seq");val a get()=frame.child("a");val lane get()=frame.str("lane")}
    private class Held(val id:String,val m:String,val a:JSONObject,val side:String,var h:String,val srv:Boolean)
    private class Togo(val round:Int,val sides:List<String>,val count:Long,val ready:Long) {var at:Long?=null;val held=mutableListOf<Held>()}
    private class Match(val n:Int,val meta:JSONObject,val h0:String,val at:Long,var snap:String,val game:ServerGame,val host:String,val lanes:JSONObject?) {
        var seq=0;var h=h0;var over=false;var togo:Togo?=null
        val acts=mutableListOf<Act>()
        val seats=mutableMapOf<String,List<String>>()
    }

    private val dir=Files.createTempDirectory("played-pitch").toFile()
    private val server=MockWebServer()
    val http:String
    val members=linkedMapOf<String,Member>()
    /** Everything the players sent, and each request to the api. */
    val sent=java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
    val asked=java.util.concurrent.CopyOnWriteArrayList<String>()
    val record=obj("code" to code,"mode" to "invite","scene" to "day","variant" to variant,"game" to game)
    var doc:JSONObject=obj("variant" to variant.takeIf {it!="kubb"},"game" to game,"settings" to obj("scene" to when(variant) {
        "speed" -> "speedway";"baseball" -> "ballpark";"power" -> "forge";else -> "day"}))
    var host:String?=null;private set
    /** Whether the bots throw by themselves; how long somebody may be away. */
    @Volatile var botsThrow=true
    @Volatile var awayMs=30_000L
    /** The next action is refused for this. */
    @Volatile var refuseNext:String?=null
    /** Somebody else's write comes just before the next one of the lobby. */
    @Volatile var beatNext=false
    /** The next start is refused for this. */
    @Volatile var refuseStart:String?=null
    /** The next action is stored and its answer lost with the line. */
    @Volatile var dropNext=false
    /** The next action goes down with its sender's line: the pitch never has it. */
    @Volatile var loseNext=false
    /** What the pitch says to these waits until [catchUp]. */
    private val slow=mutableMapOf<String,MutableList<String>>()
    @Synchronized fun lag(id:String) {slow[id]=mutableListOf()}
    @Synchronized fun catchUp() {val waiting=slow.toMap();slow.clear();for((id,all) in waiting)for(x in all)members[id]?.ws?.send(x)}
    /** The PIN asked at the door, and how long a wrong one waits. */
    @Volatile var pin=""
    @Volatile var pinWait=0L
    /** When the side that waits may end the match, given with the match itself. */
    @Volatile var claim=0L
    /** How many times a line has come in. */
    @Volatile var joins=0;private set
    private var s=0;private var v=1;private var by:String?=null
    private var skipped=0L
    private var match:Match?=null
    @Volatile private var closed=false
    private val now get()=System.currentTimeMillis()+skipped
    val n get()=match?.n ?: 0
    val seq get()=match?.seq ?: 0
    val over get()=match?.over==true
    val meta get()=match?.meta ?: obj()
    val lanes get()=match?.lanes ?: obj()
    val hash get()=match?.h.orEmpty()
    @Synchronized fun acts()=match?.acts?.toList().orEmpty()
    fun need()=synchronized(this) {match!!.game.need()}
    fun frames(t:String)=sent.filter {it.str("t")==t}

    init {
        server.start(InetAddress.getByName("127.0.0.1"),0)
        http="http://127.0.0.1:${server.port}"
        server.dispatcher=object:Dispatcher() {
            override fun dispatch(request:RecordedRequest):MockResponse {
                val path=request.path.orEmpty()
                asked+=(request.method+" "+path)
                api(request)?.let {return it}
                return when(path.substringBefore('?')) {
                    "/ws" -> MockResponse().withWebSocketUpgrade(Link())
                    "/api/modes" -> MockResponse().setBody("""{"engine":"4.1","disabled":[]}""")
                    "/api/pitch/$code" -> MockResponse().setBody(obj("pitch" to record).toString())
                    "/api/account/card-token" -> MockResponse().setBody(obj("card" to request.getHeader("Cookie").orEmpty().substringAfter("tw_session=").substringBefore(';'),
                        "expires" to System.currentTimeMillis()+3_600_000).toString())
                    else -> MockResponse().setBody("{}")
                }
            }
        }
        thread(isDaemon=true,name="played-pitch") {while(!closed) {synchronized(this) {if(!closed)serveDue()};Thread.sleep(5)}}
    }

    private inner class Link:WebSocketListener() {
        override fun onMessage(webSocket:WebSocket,text:String) {synchronized(this@PlayedPitch) {if(!closed)handle(webSocket,JSONObject(text))}}
        override fun onClosing(webSocket:WebSocket,code:Int,reason:String) {webSocket.close(1000,null);left(webSocket)}
        override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?)=left(webSocket)
        private fun left(ws:WebSocket) {synchronized(this@PlayedPitch) {if(!closed)members.values.find {it.ws===ws}?.let {gone(it)}}}
    }
    private fun WebSocket.say(f:JSONObject) {
        val text=(if(f.has("ts"))f else f.put("ts",now)).toString()
        slow[members.values.find {it.ws===this}?.id]?.add(text) ?: send(text)
    }
    private fun stamped(f:JSONObject)=f.put("s",++s).put("ts",now)
    private fun tell(f:JSONObject,except:WebSocket?=null) {for(m in members.values)m.ws?.takeIf {it!==except}?.say(f.copy())}
    private fun view(m:Member)=obj("id" to m.id,"role" to m.role,"me" to m.me,"connected" to (m.ws!=null),"joined" to m.joined,"since" to m.since,"card" to m.card).apply {if(m.any)put("any",true)}
    private fun memberFrame(m:Member)=stamped(obj("t" to "member","member" to view(m),"host" to host))

    /** The pitch's word that too much was sent, naming nothing: it says so once. */
    @Synchronized fun tooMuch(id:String) {members.getValue(id).ws!!.say(obj("t" to "error","code" to "rate"))}
    /** Somebody else comes in to watch. */
    @Synchronized fun visitor(id:String) {members[id]=Member(id,"observer",obj("name" to "Quiet Willow"),now);tell(memberFrame(members.getValue(id)))}
    /** Their line is closed for good, with no word of why but the close itself. */
    @Synchronized fun closeFor(id:String,reason:String) {members.getValue(id).ws!!.close(4001,reason)}
    /** What waits for [id] as far as the last of [t], and no further. */
    @Synchronized fun catchUpTo(id:String,t:String) {
        val waiting=slow.getValue(id);val last=waiting.indexOfLast {JSONObject(it).str("t")==t}
        repeat(last+1) {members[id]?.ws?.send(waiting.removeAt(0))}
    }
    /** Who cannot get back in for now. */
    val shut=java.util.concurrent.CopyOnWriteArraySet<String>()
    /** Somebody's line drops, as long ago as [ago]; with [next] they stay away and the pitch has that host. */
    @Synchronized fun away(id:String,ago:Long=0,next:String?=null) {if(next!=null) {shut+=id;host=next};val m=members.getValue(id);val ws=m.ws;m.ws=null;ws?.close(1001,"cut");gone(m,ago)}
    private fun gone(m:Member,ago:Long=0) {m.ws=null;m.since=now-ago;tell(memberFrame(m))}
    /** Time goes by for the pitch alone. */
    @Synchronized fun skip(ms:Long) {skipped+=ms}

    private fun togoView(t:Togo)=obj("round" to t.round,"held" to list(t.held.map {it.side})).put("at",t.at ?: JSONObject.NULL)
    private fun matchView(n:Int?,seq:Int?):Any {
        val M=match ?: return JSONObject.NULL
        val f=obj("n" to M.n,"seq" to M.seq,"h" to M.h,"over" to M.over,"served" to true)
        if(claim>0)f.put("claim",claim)
        M.togo?.let {f.put("togo",togoView(it))}
        M.lanes?.let {f.put("lanes",it).put("k",JSONObject(M.acts.groupingBy {it.lane}.eachCount() as Map<*,*>))}
        return if(M.lanes==null && n==M.n && seq!=null && seq in 0..M.seq)f.put("full",false).put("acts",list(M.acts.filter {it.seq>seq}.map {it.frame}))
        else f.put("full",true).put("at",M.at).put("h0",M.h0).put("meta",M.meta).put("snap",M.snap)
    }
    private fun succeed() {if(host==null || host !in members)host=members.values.filter {it.ws!=null && it.role=="player"}.minByOrNull {it.joined}?.id}

    private fun handle(ws:WebSocket,f:JSONObject) {
        sent+=f
        val t=f.str("t")
        if(t=="ping")return ws.say(obj("t" to "pong")).let {}
        if(t=="join")return join(ws,f)
        val me=members.values.find {it.ws===ws} ?: return ws.say(obj("t" to "error","code" to "not-joined","re" to t)).let {}
        fun no()=ws.say(obj("t" to "no","re" to t,"id" to f.opt("id"),"v" to v,"by" to by,"doc" to doc))
        fun error(code:String)=ws.say(obj("t" to "error","code" to code,"message" to code,"re" to t,"id" to f.opt("id")))
        fun ok()=stamped(obj("t" to "ok","re" to t,"id" to f.opt("id"),"v" to v))
        fun write() {v=f.getInt("base")+1;by=me.id;doc=f.getJSONObject("doc")}
        when(t) {
            "me" -> {merge(me,f.child("me"));tell(memberFrame(me))}
            "set" -> {
                if(beatNext) {beatNext=false;v++;by="else"}
                if(f.optInt("base",-1)!=v)return no().let {}
                write()
                val ok=ok()
                tell(obj("t" to "doc","v" to v,"by" to me.id,"doc" to doc,"s" to s,"ts" to ok.get("ts")),ws);ws.say(ok)
            }
            "start" -> {
                if(me.id!=host)return error("not-host").let {}
                refuseStart?.let {why->
                    refuseStart=null
                    return ws.say(obj("t" to "error","re" to "start","id" to f.opt("id"),"code" to why,"why" to "account".takeIf {why=="variant"},
                        "options" to list(listOf("later")).takeIf {why=="options"},"message" to "The server's English.")).let {}
                }
                val n=this.n+1
                if(f.optInt("n")!=n)return error("bad-match").let {}
                if(f.optInt("base",-1)!=v)return no().let {}
                val at=now+5
                val game=try {ServerGame(f.str("snap"),at,now)} catch(e:Exception) {System.err.println("start refused: ${e.message}");return error("bad-message").let {}}
                write()
                match?.game?.close()
                val M=Match(n,f.child("meta"),f.str("h"),at,f.str("snap"),game,me.id,if(game.race)f.child("lanes") else null)
                val players=M.meta.child("players")
                for(side in players.keys())M.seats[side]=players.items(side).filter {!it.optBoolean("cpu")}.map {it.str("id")}
                M.togo=togo(game)
                match=M
                val more=obj("served" to true,"n" to n,"lanes" to M.lanes)
                val ok=ok()
                fun JSONObject.with()=apply {for(k in more.keys())put(k,more.get(k))}
                tell(obj("t" to "start","m" to me.id,"v" to v,"by" to me.id,"doc" to doc,"h" to M.h0,"snap" to M.snap,"meta" to M.meta,"s" to s,"ts" to ok.get("ts")).with(),ws)
                ws.say(ok.with())
            }
            "act" -> act(ws,me,f)
            "cast" -> tell(obj("t" to "cast","m" to me.id,"s" to s,"d" to f.opt("d")),ws)
            "resync" -> ws.say(obj("t" to "state","s" to s,"host" to host,"members" to list(members.values.map(::view)),"v" to v,"by" to by,"doc" to doc,"match" to matchView(null,null)))
            "kick" -> {
                val who=members.remove(f.str("member")) ?: return error("bad-member").let {}
                tell(stamped(obj("t" to "left","id" to who.id,"host" to host,"kicked" to true)))
                who.ws?.say(obj("t" to "error","code" to "replaced","message" to "replaced","why" to "kicked"));who.ws?.close(4001,"kicked")
            }
            "leave" -> {
                members.remove(me.id);succeed()
                tell(stamped(obj("t" to "left","id" to me.id,"host" to host)));ws.say(obj("t" to "bye"))
            }
            "emote" -> tell(obj("t" to "emote","m" to me.id,"id" to f.str("id")),ws)
            "open","record","pin" -> {}
            else -> error("bad-message")
        }
    }
    private fun merge(m:Member,fields:JSONObject) {for(k in fields.keys())if(fields.isNull(k))m.me.remove(k) else m.me.put(k,fields.get(k))}
    private fun join(ws:WebSocket,f:JSONObject) {
        if(pin.isNotEmpty() && f.str("pin")!=pin)return ws.say(obj("t" to "error","re" to "join","code" to "pin",
            "why" to if(pinWait>0)"wait" else if(f.str("pin").isEmpty())"needed" else "wrong","retry" to pinWait.takeIf {it>0},
            "pitch" to obj("name" to null,"scene" to "beach","host" to "Sunny Holly"))).let {}
        // a seat is its account's: whoever comes back with its card is that member again
        val card=f.str("card")
        if(f.str("member") in shut)return ws.close(1001,"shut").let {}
        val id=members.values.find {card.isNotEmpty() && it.card?.str("acct")==card && it.id!=f.str("member")}?.id ?: f.str("member")
        val m=members.getOrPut(id) {Member(id,f.str("role","player"),obj(),maxOf(now,(members.values.maxOfOrNull {it.joined} ?: 0)+1))}
        merge(m,f.child("me"))
        m.any=f.str("variant")=="any"
        m.card=if(card.isEmpty())null else obj("acct" to card,"name" to m.me.str("name"),"king" to "day","country" to "","signedIn" to true)
        val old=m.ws;m.ws=ws;m.since=now
        succeed()
        tell(memberFrame(m),ws)
        if(old!=null && old!==ws) {old.say(obj("t" to "error","code" to "replaced","message" to "replaced"));old.close(4001,"replaced")}
        val a=obj("t" to "joined","pitch" to code,"you" to id,"role" to m.role,"host" to host,"s" to s,"ts" to now,"members" to list(members.values.map(::view)),
            "limits" to obj("docBytes" to 65536,"resumeMax" to 64,"lanes" to 16),"v" to v,"by" to by,"match" to matchView(if(f.has("n"))f.optInt("n") else null,if(f.has("seq"))f.optInt("seq") else null),
            "rev" to 3,"key" to m.key)
        if(f.optInt("v",-1)!=v)a.put("doc",doc)
        if(card.isNotEmpty())a.put("card",obj("taken" to true))
        joins++
        ws.say(a)
    }
    /** Somebody leaves for good. */
    @Synchronized fun drop(id:String) {
        val m=members.remove(id) ?: return
        m.ws?.close(1001,"cut");succeed()
        tell(stamped(obj("t" to "left","id" to id,"host" to host)))
    }

    // the match (the web's core.ts, section 5c)

    private fun togo(game:ServerGame)=game.togo()?.let {(round,owe,count)->Togo(round,owe,count,now)}
    private fun tellTogo(M:Match) {val t=M.togo ?: return;val f=togoView(t).put("t","togo").put("n",M.n);tell(stamped(f))}
    /** Since when none of [ids] has been here; null while one is. */
    private fun away(ids:List<String>)=if(ids.any {members[it]?.ws!=null})null else ids.mapNotNull {members[it]?.since}.maxOrNull() ?: match!!.at
    private fun serveDue() {
        val M=match ?: return
        if(M.over)return
        M.togo?.let {return count(M,it)}
        if(M.game.race)for((lane,ids) in M.seats.toMap())if(ids.isNotEmpty()) {
            val since=away(ids) ?: continue
            if(now<maxOf(M.at,since)+awayMs)continue
            M.seats[lane]=emptyList()
            commit(M,M.game.gone(lane,now))
        }
        if(botsThrow || M.game.race)commit(M,M.game.serve(now))
    }
    @Synchronized fun botThrows() {val M=match!!;skipped+=10_000;commit(M,M.game.serve(now))}
    @Synchronized fun givesUp(side:String) {val M=match!!;if(M.game.race) {commit(M,M.game.gone(side,now));return}
        commit(M,M.game.giveUp(side,now))}
    private fun count(M:Match,t:Togo) {
        fun has(side:String)=t.held.any {it.side==side}
        val waits=t.sides.filter {!has(it)}.mapNotNull {away(M.seats[it].orEmpty())}.maxOrNull()?.let {now<it+awayMs}==true
        val at=t.at
        if(at==null) {if(!waits) {t.at=maxOf(now,t.ready)+t.count;tellTogo(M)}}
        else if(now<at && waits) {t.at=null;tellTogo(M)}
        else if(now>=at+8000)for(side in t.sides)if(!has(side)) {
            val a=obj("type" to "togoMiss","side" to side,"round" to t.round)
            if(M.game.act(a,M.host,M.host,null,now).ok)hold(M,t,Held("srv-${M.n}-togo-${t.round}-$side",M.host,a,side,M.game.hash(),true))
        }
    }
    private fun hold(M:Match,t:Togo,held:Held) {
        t.held+=held
        if(t.held.size<t.sides.size)tellTogo(M) else commit(M,emptyList())
    }
    private fun commit(M:Match,more:List<ServerGame.Played>,by:Triple<String,String,WebSocket>?=null):Act? {
        val t=M.togo
        val on=t!=null && M.game.togo()?.first==t.round
        val held=if(on)emptyList() else t?.held.orEmpty()
        val played=held.map {ServerGame.Played(it.a)}+more
        if(played.isEmpty())return null
        if(on && t!!.held.isNotEmpty())M.game.rewind(M.snap,more.map {it.a})
        val head=M.game.engine.call("snapshotWithHash");val snap=head.str("snap");val hash=head.str("hash")
        var last:Act?=null
        for((i,p) in played.withIndex()) {
            val end=i==played.lastIndex
            val kept=held.getOrNull(i)
            val mine=by.takeIf {kept==null && end}
            val seq=M.seq+1
            val f=stamped(obj("t" to "act","m" to (kept?.m ?: mine?.second ?: M.host),"id" to (kept?.id ?: mine?.first ?: "srv-${M.n}-$seq"),"n" to M.n,"seq" to seq,"a" to p.a))
            val over=end && M.game.over
            if(p.lane==null || over)f.put("h",kept?.h ?: hash)
            if(over)f.put("over",true)
            if(p.lane!=null) {
                f.put("lane",p.lane).put("k",M.acts.count {it.lane==p.lane}+1)
                for(k in p.told.keys())f.put(k,p.told.get(k))
            }
            if(kept?.srv ?: (mine==null))f.put("srv",true)
            last=Act(f);M.acts+=last;M.seq=seq
            tell(f,mine?.third?.takeIf {!M.game.race})
        }
        M.h=hash;M.snap=snap;M.over=M.game.over
        if(on)for(h in t!!.held) {M.game.again(h.a);h.h=M.game.hash()}
        else M.togo=if(M.over)null else togo(M.game)
        return last
    }
    private fun act(ws:WebSocket,me:Member,f:JSONObject) {
        val id=f.str("id");val a=f.child("a")
        if(loseNext) {loseNext=false;ws.close(1001,"cut");gone(me);return}
        fun answer(x:JSONObject) {if(dropNext) {dropNext=false;ws.close(1001,"cut");members[me.id]?.let {gone(it)}} else ws.say(x)}
        fun done(r:Act,dup:Boolean) {
            val x=obj("t" to "ok","re" to "act","id" to id,"n" to r.frame.optInt("n"),"seq" to r.seq,"s" to r.frame.get("s"),"ts" to r.frame.get("ts"))
            for(k in listOf("h","lane","k"))if(r.frame.has(k))x.put(k,r.frame.get(k))
            answer(if(dup)x.put("dup",true) else x)
        }
        val M=match
        fun refuse(why:String,more:JSONObject=obj()) {
            ws.say(more.put("t","refused").put("id",id).put("n",f.opt("n")).put("seq",f.opt("seq")).put("why",why)
                .put("head",M?.let {obj("n" to it.n,"seq" to it.seq,"h" to it.h,"over" to it.over)}))
        }
        if(M==null || f.optInt("n")!=M.n)return refuse("match")
        M.acts.find {it.id==id}?.let {return done(it,true)}
        val holds=obj("t" to "ok","re" to "act","id" to id,"n" to M.n,"held" to true)
        if(M.togo?.held?.any {it.id==id}==true)return answer(holds.put("dup",true))
        val type=a.str("type");val toGo=type.startsWith("togo")
        val plays=M.seats.values.any {me.id in it}
        val why=refuseNext ?: when {
            M.over -> "over"
            !plays && me.id!=host -> "sender"
            !M.game.race && !toGo && type!="resign" && f.optInt("seq")!=M.seq+1 -> "seq"
            else -> null
        }
        refuseNext=null
        if(why=="unsaid")return
        if(why=="rate-unsaid")return ws.say(obj("t" to "error","code" to "rate")).let {}
        if(why=="rate")return ws.say(obj("t" to "error","code" to "rate","re" to "act","id" to id)).let {}
        if(why!=null)return refuse(why)
        val from=if(f.optBoolean("claim"))M.seats.values.first {me.id !in it}.first() else me.id
        val side=if(toGo)a.str("side") else M.game.need().str("side")
        val stands=me.id==host && M.seats[side]?.let {away(it)!=null}==true
        val out=try {M.game.act(a,from,me.id.takeIf {stands},doc.child("match").optJSONObject("players"),now)} catch(_:EngineException) {return refuse("engine")}
        if(out.ok && toGo && M.togo!=null) {
            hold(M,M.togo!!,Held(id,from,a,side,M.game.hash(),false))
            return M.acts.find {it.id==id}?.let {done(it,false)} ?: answer(holds)
        }
        val r=commit(M,out.acts,if(out.ok)Triple(id,from,ws) else null)
        if(out.ok && r!=null)return done(r,false)
        val more=obj("because" to out.why.ifEmpty {null})
        if(out.lane.isNotEmpty())more.put("lane",out.lane).put("state",out.state)
        refuse(out.refused.ifEmpty {"engine"},more)
    }

    // the players

    val games=mutableListOf<Game>()
    fun folder(id:String)=dir.resolve(id)
    /** An app on this machine, signed in as [id] with a card, or a guest. */
    fun player(id:String,name:String,signedIn:Boolean=true,newcomer:Boolean=false):Game {
        val folder=dir.resolve(id)
        val credentials=object:Credentials {
            private val values=mutableMapOf<String,String?>().apply {if(signedIn)put("account","tw_session=$id")}
            @Synchronized override fun read(key:String)=values[key]
            @Synchronized override fun put(key:String,value:String?) {values[key]=value}
        }
        if(!newcomer)Checkpoints(folder,"hand-progress").save(obj("returning" to true))
        if(!signedIn)Checkpoints(folder,"preferences").save(Preferences(Backyard(level="easy"),name).json())
        return Game(folder,Endpoints(http,http.replace("http","ws"),http,true),carried=EngineCatalog(),localCredentials=credentials.takeIf {signedIn})
            .apply {if(signedIn)setAccount(obj("id" to id,"card" to obj("name" to name)))}.also {games+=it}
    }
    suspend fun until(label:String,seconds:Int=40,done:()->Boolean) {
        val end=System.nanoTime()+seconds*1_000_000_000L
        while(System.nanoTime()<end) {
            games.forEach {if(it.page==Page.BOARD && !it.hidden)it.session.tick(.016)}
            if(done())return
            delay(16)
        }
        error(label+" "+games.joinToString {"${it.page}/${it.pitch?.n}/${it.pitch?.seq}/${it.pitch?.status}/${it.session.kind}/${it.error}"}+" server $n/$seq/$over")
    }
    /** A press would count now: their throw, no word over the pitch to end first, and the line may be written to. */
    fun mayThrow(g:Game)=g.session.ready && !g.session.busy && g.session.gate()
    fun leave(g:Game) {games-=g;g.close()}
    override fun close() {
        games.forEach {it.close()}
        synchronized(this) {closed=true;match?.game?.close()}
        runCatching {server.shutdown()}
        dir.deleteRecursively()
    }
}
