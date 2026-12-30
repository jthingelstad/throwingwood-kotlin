package com.throwingwood.pitch

import com.throwingwood.engine.*
import kotlinx.coroutines.*
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.random.Random

/** The words of `contract/words.json` `active`. */
const val ACTIVE_TITLE="Playing on another device"
const val ACTIVE_LINE="Play here instead?"
const val ACTIVE_USE_HERE="USE HERE"
const val ACTIVE_HOME="HOME"
const val ACTIVE_FAILED="That didn't work. Try again."
const val ACTIVE_SHOP="Playing on another device"

/**
 * One pitch on the socket (PROTOCOL.md 5c). The pitch server plays the match itself, on the engine this build
 * carries: this device sends its own player's actions and takes everybody's in the pitch's order. The first engine
 * is the newest, which the lobby's reducers and every new match run on; a match on another is shown as old
 * ([oldMatch]). State and Lua belong to the UI dispatcher.
 */
private fun JSONObject.ids(key: String)=optJSONArray(key)?.let { a -> List(a.length()) { a.getString(it) } }.orEmpty()

class Pitch(private val api: Transport, private val engines: LuaCatalog, private val scope: CoroutineScope,
            val code: String, val observer: Boolean, private val name: String,
            level: String, pin: String, private val make: Boolean,
            val invite:ModePitch?=null) {
    /** The game the pitch is on: its document's, or the one it was opened for until that is here. */
    val mode get()=if(doc.length()==0)invite?.mode ?: KubbMode.KUBB else KubbMode.of(doc) ?: KubbMode.KUBB
    val modePitch get()=mode!=KubbMode.KUBB
    val race get()=mode.race
    /** Kubb 99: a lane for everybody, with bots in the rest. */
    val many get()=mode==KubbMode.MANY
    var modeAccess:()->Boolean={false}
    /** The welcome stands in front of a mode's lobby: to play or only to watch is theirs to say first. */
    var welcoming:()->Boolean={false}
    /** They play: the free place in a mode's pitch is taken now. */
    fun sit() {if(modePitch) {fillSeat();update()}}
    /** They had a place of their own here already, or were given one: from then on it is theirs to take or leave. */
    private var placed=false
    /** The version of the document the place by itself was asked on: once on each, until it is given. */
    private var seating=-1
    /** The game on the pitch became another, chosen by the host: the board and the lobby follow it. */
    var onGame:(KubbMode)->Unit={}
    private var playing:KubbMode?=null
    private var retriedCard=false
    /** Nothing of this member's waits for its answer. A race's actions go out as they are made. */
    val live get()=connected && !resyncing && sent==null && (race || own.none {!it.held})
    /** A pitch for a build that carries one engine (the tests' stand-in). */
    constructor(api: Transport, engine: Lua, scope: CoroutineScope, code: String, observer: Boolean, name: String,
                level: String, pin: String, make: Boolean) : this(api, OneEngine(engine), scope, code, observer, name, level, pin, make)
    /** The newest engine: the lobby's reducers, as the web runs them. */
    var paymentMade: Long? = null
        private set
    private val newest by lazy { engines.lua(engines.carries.first()) }
    /** The engine of the match on the board: null in the lobby and for a match this build does not carry. */
    var matchEngine: Lua? = null
        private set
    /** The match number of a match on an engine this build does not carry: shown as an old match, never played. */
    private var oldAt = -1
    /** The match on the pitch is on an engine this build does not carry ([EngineWords.OLD_MATCH]). */
    val oldMatch get() = n > 0 && oldAt == n
    var update: () -> Unit = {}
    var installed: () -> Unit = {}
    /** Another device's action, applied here: the engine's result and the action. */
    var onMove: (JSONObject, JSONObject) -> Unit = { _,_ -> }
    var controlChanged: ()->Unit = {}
    /** Somebody came, went or lost their line, and who may act here is as it was. */
    var rosterChanged: ()->Unit = {}
    /** The pitch did not take this player's resignation: the match goes on. */
    var resignRefused: ()->Unit = {}
    /** An emote another member sent: its id, the place (`spectator` for a watcher's, else
     *  `opponent`) and the member who sent it. */
    var onEmote: (String, String, String) -> Unit = { _,_,_ -> }
    var onHouse: (String) -> Unit = {}
    var available: () -> Boolean = { true }
    /** An error that put the match out of step, for the app's error report. */
    var problem: (Throwable) -> Unit = {}
    /** This member's throw (`me.throw`, none for Standard), sent at join and by [setThrow]. */
    var level=level
        private set
    private var socket: WebSocket?=null
    /** Opens the pitch's socket: the server's own, or a recorded exchange in the conformance tests. */
    internal var open: (String, WebSocketListener) -> WebSocket = api::open
    private var generation=0
    private var retry=0
    /** When this connection joined. */
    private var joinedAt=0L
    private var left=false
    private var wsJob: Job?=null
    private val memberKey = "pitch.$code." + if (observer) "observer" else "player"
    private var member=api.vault.read(memberKey) ?: UUID.randomUUID().toString().also { api.vault.put(memberKey,it) }
    /** A refused key is given up for a new member id once (PROTOCOL.md 3a, `bad-key`). */
    private var renewed=false
    var doc = obj()
        private set
    var members = JSONArray()
        private set
    var connected=false
        private set
    var status="Connecting…"
        private set
    /**
     * The account is in use on another device (API.md "The device in use", PROTOCOL.md 3b
     * and 5 "release"): a player's card was refused or the pitch let this device go. Final
     * until [useHere]; never a sign-out. A watcher watches on as a guest instead.
     */
    var elsewhere=false
        private set
    /** The hourly card ask while on this pitch: what keeps this device the one in use. */
    private var renewal: Job?=null
    var host=""
        private set
    /** When the frame in hand arrived: it may have waited behind a playback since. */
    private var heardAt=0L
    internal var clock: () -> Long = { System.nanoTime()/1_000_000 }
    val mine get()=host==member
    val you get()=member
    val match get()=doc.child("match")
    // The host can drive both sides. Only a player in the lineup has a grade.
    val playingSide:String? get()=if(observer)null else ModePitch.sidesIn(match.child("players")).firstOrNull { side->
        match.child("players").items(side).any {it.str("id")==member && !it.optBoolean("cpu")}
    }
    /** The match number: 0 while the lobby holds no match (backToLobby sets it null), else its
     *  header's, or the last start or head the pitch sent when the header has none. */
    val n get()=doc.optJSONObject("match")?.let { m -> m.optInt("n").takeIf { it>0 } ?: matchN } ?: 0
    private var matchN=0
    var seq=0
        private set
    internal var version=0
        private set
    internal var serial=0
        private set
    /** The lobby, or a match installed here: a later join resumes from it with `v`, `n` and `seq` (PROTOCOL.md 7). */
    private var held=false
    /** A gap in `s` or a refusal asked for the whole pitch: stamped frames wait for its `state`. */
    private var resyncing=false
    /** The last action the pitch refused (`id`, `why`), and the code and `why` that ended this
     *  connection for good: what a test reads, and the app's error report. */
    internal var refused: JSONObject?=null
        private set
    val stopped get()=ended!=null
    /** What the pitch said when it asked for its PIN (PROTOCOL.md 4c): `why` (needed, wrong or wait), `retry` and
     *  `pitch` (its name, scene and host). Null once this device is in, or is refused for something else. */
    var asksPin: JSONObject?=null
        private set
    /** No PIN is taken before this ([clock]'s milliseconds): too many were wrong. */
    var pinWait=0L
        private set
    val pinWaits get()=clock()<pinWait
    /** The PIN it joins with, in memory only. */
    var pin=pin
        private set
    /** Joins again with the PIN somebody typed. */
    fun joinWithPin(digits: String) { pin=digits; connect() }
    internal var ended: JSONObject?=null
        private set
    /** The last lobby write: `landed`, and the error code when it was refused. */
    internal var lastWrite: JSONObject?=null
        private set
    private var sent: JSONObject?=null
    /** An action of this member's the pitch has not answered. A turn's was applied here before it was sent and names
     *  its place [seq] and the [hash] after it; a baton of the throw to go is played when it comes back ([unplayed]),
     *  and [held] once the pitch has it and waits for the other side's. */
    private class Own(val frame:JSONObject,val seq:Int=0,val hash:String="",val unplayed:Boolean=false) {
        val id=frame.str("id")
        val action:JSONObject=frame.child("a")
        var held=false
    }
    private val own=mutableListOf<Own>()
    internal var head=obj()
        private set
    internal var start=obj()
        private set
    private var waiting=false
    /** The frames not yet taken, each with when it arrived and when it may be shown: a throw waits for its aim. */
    private val inbound=ArrayDeque<Triple<JSONObject,Long,Long>>()
    /** The ids of this member's writes not yet answered: one at most, but for a race's lanes. */
    internal val outbox get()=listOfNotNull(sent?.str("id"))+own.map {it.id}
    val canWrite get()=live && !observer
    /** Actions received and not yet shown: what a watcher is behind by. */
    val backlog get()=inbound.count { it.first.str("t")=="act" }
    private var controlsSomething=false
    /** Who this device may act for, as [controls] last found it: somebody coming or going seldom changes it. */
    private var holds=""
    /**
     * A watcher (the web's Game.watcher()): in a match with no side of its own and no seat it
     * plays. Only a watcher is hurried ([behind]).
     */
    val watching get()=n>0 && (observer || playingSide==null && !controlsSomething)
    /**
     * A watcher with actions waiting behind the one on its board (the web's
     * Game.catchingUp()): the board skips that playback and the rest after it, so a
     * watcher stays within the current turn. Asked each frame; false the moment it is live.
     */
    val behind get()=watching && backlog>0
    fun call(method: String,args: JSONObject=obj())=callOn(newest,method,args)
    private fun callOn(lua: Lua,method: String,args: JSONObject)=lua.call("pitch.$method",args).opt("value")
    /** What this client says it carries (`me`, `pitch.announce`). */
    private fun announcement()=call("announce",obj("carries" to JSONArray(listOf(newest.minor)),"engine" to null)) as JSONObject
    private fun context()=obj("players" to match.opt("players"),"cpu" to match.opt("cpu"),"host" to host,
        "connected" to JSONArray(members.objects().filter { it.optBoolean("connected") }.map { it.str("id") }))
    fun permission(): Boolean {
        if (!canWrite || n==0 || oldMatch) return false
        if(race)return playingSide!=null && !finished()
        val need=(matchEngine ?: return false).call("need")
        // the pitch throws for the bots; a baton of the throw to go that is in stays in
        if(need.optBoolean("cpu") || need.str("kind")=="togo" && own.any {it.unplayed})return false
        return call("mayAct",obj("ctx" to context(),"need" to need,"me" to member))==true
    }
    private fun finished()=matchEngine?.call("need")?.str("kind")=="over"
    /** [permission] as of the last change to the match or its members: what the board shows.
     *  A side the host may stand in for is shown only while its player is away. */
    @Volatile var shown=false
        private set
    /** The member whose turn it is has gone: their [name], and who acts for them ([mine] here,
     *  otherwise [actor], null while everyone waits). The web's awayLine. */
    data class Away(val name:String,val actor:String?,val mine:Boolean,val kind:String)
    @Volatile var away:Away?=null
        private set
    /** Whose turn it is, for the header: who acts ([name], [mine] on this device), whose throw it is when
     *  another acts for them ([owner]), a computer player in a team ([bot]) and who still owes the throw to go. */
    data class Turn(val kind:String,val name:String,val mine:Boolean,val owner:String="",val cpu:Boolean=false,
        val bot:String?=null,val many:Boolean=false,val owe:List<String> =emptyList(),
        /** Whose picture goes with it, by member id or a bot's level: who acts, and whose throw it is. */
        val actor:String="",val thrower:String="",val level:String="")
    @Volatile var turn:Turn?=null
        private set
    private fun turnNow(need:JSONObject):Turn? {
        val kind=need.str("kind")
        if(race || kind=="over" || kind.isEmpty())return null
        if(kind=="togo") {
            val owe=need.optJSONArray("owe")?.let {a->(0 until a.length()).map(a::getString)}.orEmpty()
                // whose baton is in is waited for no more, though it counts only once every side's is
                .filter {it !in togo?.held.orEmpty() && !(it==playingSide && own.any {mine->mine.unplayed})}
            return Turn(kind,"",need.str("side").isNotEmpty() && shown,owe=owe)
        }
        val actor=call("shownActor",obj("ctx" to context(),"need" to need)) as? String ?: return null
        val thrower=need.child("setup").child("thrower")
        if(actor=="cpu")return Turn(kind,"",false,cpu=true,bot=if(thrower.optBoolean("cpu") && match.str("cpu")!=need.str("side"))
            nameOf(thrower.str("key")).ifBlank {thrower.str("name")}.ifBlank {null} else null,
            level=thrower.str("level").ifBlank {doc.child("settings").str("computer","club")})
        val owner=if(kind=="throw")thrower.str("key") else ""
        return Turn(kind,nameOf(actor),shown,if(owner.isNotEmpty() && owner!=member)nameOf(owner) else "",
            many=match.child("players").items(need.str("side")).size>1,actor=actor,thrower=owner)
    }
    /** Null when nobody is away, for the computer's turn and for the one who is. */
    private fun awayNow(need:JSONObject):Away? {
        val kind=need.str("kind")
        if(race || kind=="over" || need.optBoolean("cpu"))return null
        val actor=call("shownActor",obj("ctx" to context(),"need" to need)) as? String ?: return null
        if(actor=="cpu")return null
        val here=members.objects().filter { it.optBoolean("connected") }.map { it.str("id") }
        val owner=if(kind=="throw")need.child("setup").child("thrower").str("key") else ""
        val gone=listOf(owner,actor).firstOrNull { it.isNotEmpty() && it !in here } ?: return null
        if(gone==member)return null
        return Away(nameOf(gone),if(actor in here)nameOf(actor) else null,actor==member,kind)
    }
    fun nameOf(id:String):String {
        val players=match.child("players")
        return (ModePitch.sidesIn(players).flatMap(players::items).find { it.str("id")==id }?.str("name") ?: "")
            .ifBlank { members.objects().find { it.str("id")==id }?.child("me")?.str("name") ?: "" }
    }
    fun connect() {
        // in use on another device: only USE HERE connects again (a pending resync or send must not)
        if (left || elsewhere) return
        ended=null
        generation++
        val epoch=generation
        socket?.cancel()
        inbound.clear()
        // an action not yet answered is sent again after the join, unchanged (PROTOCOL.md 7);
        // a lobby write is not: its base may be gone
        sent=null
        connected=false; resyncing=false
        status=if (retry>0) "Reconnecting…" else "Connecting…"
        Crumbs.add("net",if (retry>0) "reconnecting" else "connecting")
        update()
        wsJob=scope.launch {
            val card=if (!api.signedIn) null else try { askCard() } catch (e: CancellationException) { throw e }
                catch (e: Refusal) {
                    if (e.status==409 && e.payload.str("error")=="active-elsewhere") {
                        // a player waits for USE HERE rather than joining as a guest; a watcher watches on
                        if (!observer) { if (epoch==generation && !left) inUseElsewhere(); return@launch }
                    }
                    null
                } catch (e: Exception) { null }
            if (epoch!=generation || left) return@launch
            keepCard()
            val me=announcement().put("name",name).put("level","club")
            if (level!="standard") me.put("throw",level)
            if (ready) me.put("ready",true)
            fun hello()=obj("t" to "join","member" to member,"me" to me,
                "role" to if(observer)"observer" else "player","create" to !observer,"rev" to 3,
                "key" to api.vault.read("$memberKey.key"),"card" to card,"emotes" to 1,"pin" to pin.ifEmpty { null }).also {
                    // whatever game is on: this app follows the pitch from one to another (PROTOCOL.md 4f)
                    it.put("variant","any").put("lanes",1).put("moves",1)
                    if (!observer) it.put("matchPay",1)
                    // resume: the document version and the last action the pitch numbered here
                    if (held) it.put("v",version).put("n",n).put("seq",seq)
                }
            joinAgain={ socket?.send(hello().toString()) }
            socket=open(code,object: WebSocketListener(){
                override fun onOpen(webSocket: WebSocket,response: Response) { webSocket.send(hello().toString()) }
                override fun onMessage(webSocket: WebSocket,text: String) {
                    scope.launch {
                        if (epoch==generation && !left && text!="pong") runCatching {
                            require(text.length<1024*1024)
                            val f=JSONObject(text)
                            val at=clock()
                            val ts=(f.opt("ts") as? Number)?.toDouble()
                            // an aim is never queued: it is drawn when its time comes, or not at all
                            if(f.str("t")=="cast") {
                                if(f.str("m")!=member && aimIn.push(f.str("m"),f.child("d"),ts,at.toDouble()))onAim()
                                return@runCatching
                            }
                            // known at once, though the word itself waits behind the throw being shown:
                            // the player may leave before it is over
                            if(f.str("t")=="error" && f.str("code")=="rate" && f.str("re").let {it.isEmpty() || it=="act"})rateUntil=at+RATE_WAIT
                            val swings=!race && f.str("t")=="act" && f.child("a").str("type")=="throw"
                            inbound.addLast(Triple(f,at,at+if(swings)aimIn.holdFor(ts,at.toDouble()).toLong() else 0))
                            require(inbound.size<512)
                            drain()
                        }.onFailure { problem(it); stop("This match is out of step.") }
                    }
                }
                override fun onFailure(webSocket: WebSocket,t: Throwable,response: Response?)=dropped(epoch)
                /** The pitch closes the line (a deploy): answered, or [onClosed] never comes. */
                override fun onClosing(webSocket: WebSocket,code: Int,reason: String) {
                    webSocket.close(1000,null)
                    // this player is here on another device, or was taken off the pitch: joining again
                    // would take the place back, and the two would go on taking it from each other
                    if(code==REPLACED)scope.launch {
                        if(epoch!=generation || left)return@launch
                        val why=if(reason=="kicked")reason else ""
                        stop("replaced",why,refusal("replaced",why))
                    }
                }
                override fun onClosed(webSocket: WebSocket,code: Int,reason: String)=dropped(epoch)
            })
        }
    }
    private var joinAgain: () -> Unit = {}
    /** Until when the pitch may still drop what is sent: it has just said that too much was. */
    private var rateUntil=Long.MIN_VALUE/2
    private fun resignation(a:JSONObject)=a.str("type")=="resign"
    private fun resync() {
        if (resyncing) return
        // the engine here may hold an action the pitch refused: a join before the state comes
        // asks for the whole match
        held=false
        resyncing=true
        send(obj("t" to "resync"))
    }
    /** The account's card as it was last signed, and until when it is good. A dropped line joins again with it. */
    private var card:String?=null
    private var cardUntil=0L
    private suspend fun askCard(): String? {
        card?.takeIf {System.currentTimeMillis()<cardUntil-CARD_SPARE}?.let {return it}
        val got=api.send("account/card-token","POST",obj("pitch" to code,"watch" to true.takeIf { observer }))
        card=got.optString("card").ifBlank { null }
        cardUntil=got.optLong("expires")
        return card
    }
    /** Asks for the card again each hour while on this pitch, so this device stays the one in use. */
    private fun keepCard() {
        if (renewal?.isActive==true || !api.signedIn) return
        renewal=scope.launch {
            while (!left) {
                delay(3_600_000)
                if (left || elsewhere) break
                card=null
                runCatching { askCard() }
            }
        }
    }
    private fun inUseElsewhere() {
        elsewhere=true
        stop(ACTIVE_TITLE)
    }
    /** USE HERE: this device takes the account (`account/use-here`), then joins again with a new card. */
    suspend fun useHere() {
        try { api.send("account/use-here","POST") }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { status=ACTIVE_FAILED; update(); return }
        elsewhere=false; retry=0; card=null
        connect()
    }
    private fun dropped(epoch: Int) {
        scope.launch {
            if (epoch!=generation || left) return@launch
            // One that joins and is dropped at once, again and again, waits longer each time: only a
            // connection that held for as long as the longest wait starts the waits anew.
            if(connected && clock()-joinedAt>=Tunes.RETRY_MAX_MS)retry=0
            connected=false; status="Reconnecting…"; Crumbs.add("net","reconnecting"); update()
            delay(Tunes.retryWait(retry++))
            if (epoch==generation && !left) connect()
        }
    }
    /** Ended: [message] is what happened (a refusal's code, or words), [words] what the lobby says. */
    private fun stop(message: String, why: String="", words: String=message) {
        ended=obj("code" to message,"why" to why.ifEmpty { null })
        generation++; socket?.cancel(); socket=null; connected=false
        Crumbs.add("net",if (message=="replaced") "replaced" else "closed")
        // the app leaves the board: a join after this (USE HERE) installs the whole match again
        held=false
        status=words; sent=null; own.clear(); inbound.clear(); update()
    }
    /** Off this screen: Home, Back, the app closed or another pitch opened. A player stays on the pitch,
     *  away, as on the web (its page only closes): their seat, turn and place as host wait for them.
     *  A watcher has nothing to keep, so theirs is given up, as is a place given up on purpose ([forGood]). */
    fun leave(forGood: Boolean=observer) {
        inbound.clear()
        // Not answered yet: the pitch may have dropped them for their rate, and its word of that may still be
        // on its way or behind a menu. They go once more in a moment (what it has is only answered again), and
        // the line stays that long, whatever becomes of this screen.
        val late=if(connected)own.filter {!it.held}.map {it.frame.toString()} else emptyList()
        // made while the whole match was asked for, they have not gone at all
        if(resyncing && rateUntil<=clock())late.forEach {socket?.send(it)}
        left=true; generation++; wsJob?.cancel(); renewal?.cancel()
        socket?.let {line->
            fun go() {
                late.forEach(line::send)
                if(forGood)line.send("""{"t":"leave"}""")
                line.close(1000,null)
            }
            if(late.isNotEmpty())CoroutineScope(Dispatchers.Default).launch {delay(RATE_WAIT);go()} else go()
        }
        socket=null; connected=false
        Crumbs.add("net","closed")
    }
    fun drain() {
        if (waiting) return
        waiting=true
        val from=clock()
        try {
            while(inbound.isNotEmpty()) {
                // many at once: a few, then the screen, then the rest
                if(clock()-from>Tunes.DRAIN_MS) {
                    scope.launch { delay(16); drain() }
                    break
                }
                val (f,at,due)=inbound.first()
                if (due>clock()) {
                    scope.launch { delay(due-clock()); drain() }
                    break
                }
                if (!available() && f.str("t") !in listOf("emote","cast","ok","pong")) {
                    scope.launch { delay(35); drain() }
                    break
                }
                inbound.removeFirst()
                heardAt=at
                receive(f)
            }
        } catch (e: Exception) { problem(e); stop("This match is out of step.") }
        finally { waiting=false }
    }
    private fun send(message: JSONObject) {
        if (socket?.send(message.toString())!=true && !stopped) connect()
    }
    private fun write(message: JSONObject) {
        check(canWrite)
        editing=null
        sent=message.put("id",UUID.randomUUID().toString())
        send(message)
        update()
    }
    /** The change being written, made again when someone else wrote first: how, with what, and how often so far. */
    private var editing: Triple<String,JSONObject,Int>?=null
    /** A change to the lobby. Someone else's that came first is kept, and this one made on top of it (the web's `update`). */
    fun edit(method: String,args: JSONObject)=edit(method,args,1)
    private fun edit(method: String,args: JSONObject,tries: Int) {
        if (!canWrite) return
        val next=call(method,args.put("doc",doc)) as? JSONObject ?: return
        if(status==CHOOSE_SIDE)status="" // the sides are changing
        write(obj("t" to "set","base" to version,"doc" to next))
        editing=Triple(method,args,tries)
    }
    /**
     * The host's first write on a new pitch, as the web's `made`: their own [options], and the [record]'s scene,
     * name, tag and who can join, the same the pitch server writes from it.
     */
    fun setOut(options:JSONObject,record:JSONObject) {
        if(!canWrite || !mine)return
        val set=call("setOptions",obj("doc" to doc,"options" to options)) as? JSONObject
        val own=if(record.str("scene").isEmpty())null else call("setPitch",obj("doc" to (set ?: doc),"pitch" to obj("scene" to record.str("scene"),
            "open" to record.optBoolean("open",record.str("mode")=="open"),"name" to record.str("name").ifEmpty {null},"tag" to record.str("tag").ifEmpty {null}))) as? JSONObject
        (own ?: set)?.let {write(obj("t" to "set","base" to version,"doc" to it))}
    }
    /** The host's own fields of the document, which the engine's reducers keep as they are (the web's
     *  setSides and setTeamName): how many seats a side shows, and a side's team name. */
    private fun put(change:JSONObject.()->Unit) {
        if(!canWrite || !mine)return
        write(obj("t" to "set","base" to version,"doc" to JSONObject(doc.toString()).apply(change)))
    }
    fun setSides(n:Int) { if(n in LobbySeats.SIDES && n!=LobbySeats.sidesOf(doc))put {put("sides",n)} }
    /** The team name the host picked for [side], if the engine makes such a name. */
    fun teamName(side:String)=doc.child("teamNames").str(side).takeIf {it.isNotEmpty() && teamPasses(it)}
    /** The host the PIN gate names, once the engine has passed the name: null for none. */
    val asksHost:String? get() {
        val name=asksPin?.child("pitch")?.str("host").orEmpty().ifEmpty {return null}
        val said=runCatching {newest.call("names.check",obj("document" to obj(),"members" to JSONArray().put(obj("id" to "host","me" to obj("name" to name)))))}.getOrNull()
        return name.takeIf {said?.optBoolean("allowed")==true && said.items("names").any {it.optBoolean("ok")}}
    }
    private fun teamPasses(name:String)=(newest.call("names.valid",obj("kind" to "team","text" to name))).optBoolean("ok")
    fun setTeamName(side:String,name:String) {
        if(teamPasses(name))put {put("teamNames",JSONObject(child("teamNames").toString()).put(side,name))}
    }
    /** The host deals the same people and bots to the two sides again. False when it could not. */
    fun shuffleTeams(random:Random=Random):Boolean {
        if(!canWrite || !mine)return false
        fun teams(d:JSONObject)=(call("lobbyOf",obj("doc" to d)) as JSONObject).child("teams").let {t->listOf("A","B").associateWith {t.ids(it)}}
        val was=teams(doc)
        fun same(a:Map<String,List<String>>,b:Map<String,List<String>>)=listOf("A","B").all {a.getValue(it).toSet()==b.getValue(it).toSet()}
        // a deal that moves nobody would still start a new series: deal again, a few times
        val to=(0..8).firstNotNullOfOrNull {LobbySeats.shuffled(was,random).takeIf {!same(it,was)}} ?: return false
        var d=doc
        fun step(method:String,args:JSONObject)=(call(method,args.put("doc",d)) as? JSONObject)?.also {d=it}!=null
        fun bot(id:String)=id.startsWith("cpu:")
        // everyone off, then the bots to their places, in passes, since a full side frees a seat first
        for(id in was.values.flatten())if(!bot(id))step("joinTeam",obj("id" to id,"side" to JSONObject.NULL))
        var moved=true
        while(moved) {
            moved=false
            for((side,ids) in to)for(id in ids)if(bot(id) && id !in teams(d).getValue(side) && step("moveComputer",obj("id" to id,"side" to side)))moved=true
        }
        for((side,ids) in to)ids.forEachIndexed {i,id->if(bot(id))step("moveComputer",obj("id" to id,"side" to side,"index" to i))}
        for((side,ids) in to)for(id in ids)if(!bot(id))step("joinTeam",obj("id" to id,"side" to side))
        if(!same(teams(d),to))return false
        write(obj("t" to "set","base" to version,"doc" to d))
        return true
    }
    /** READY, a guest's word to the host (`me.ready`): off again when the seat is left or a game starts. */
    var ready=false
        private set
    fun setReady(on:Boolean) {
        if(on==ready)return
        ready=on
        if(connected)send(obj("t" to "me","me" to obj("ready" to if(on)true else JSONObject.NULL)))
        update()
    }
    private fun unready() {
        if(ready && (n>0 || listOf("A","B").none {member in doc.child("teams").ids(it)}))setReady(false)
    }
    /** The host takes a member off the pitch for good (PROTOCOL.md "kick"). Everyone hears `left`. */
    fun kick(id:String) { if(mine && connected && id!=member)send(obj("t" to "kick","member" to id)) }
    /** A guest's new name, told to everybody here. */
    fun setName(next:String) { if(connected)send(obj("t" to "me","me" to obj("name" to next))) }
    /** The pitch's record changed (its scene): the pitch reads it again and sends the new document. */
    fun askRecord() { if(connected && !observer)send(obj("t" to "record")) }
    private val CHOOSE_SIDE="Choose a side first."
    /** How often one change is written before "Try again" is said (the web's `tries`). */
    private val EDIT_TRIES=5
    /** The host starts the next match: set by the app (it holds the clock). */
    var startAgain: () -> Unit = {}
    private var againFor=-1
    /** The teams PLAY AGAIN began to wait with, and for which match number. */
    private var againWait:Pair<Int,String>?=null
    /** The people with a seat who are not on the pitch now, by id. */
    private fun seatsAway():List<String> {
        val here=members.objects().filter { it.optBoolean("connected") }.map { it.str("id") }
        return listOf("A","B").flatMap { doc.child("teams").ids(it) }.filter { !it.startsWith("cpu:") && it !in here }
    }
    /** In the lobby: who a PLAY AGAIN waits for, by name. Any other game starts without them and keeps their turn. */
    val waitingFor:String? get()=if(n!=0 || !connected || asked()==null)null
        else seatsAway().firstOrNull { it!=member }?.let(::nameOf)
    /** The lobby, while a PLAY AGAIN waits for its answer. */
    private fun asked()=(call("lobbyOf",obj("doc" to doc)) as? JSONObject)
        ?.takeIf { it.optBoolean("again") && !it.optBoolean("started") && it.optInt("n",-1)!=againFor }
    /** PLAY AGAIN pressed by any player (engine 1.13.1, the document's `again`): the host
     *  starts the next match with the same teams and options, once a match number, as the
     *  web's startAgain and the iPhone's do. */
    private fun checkAgain() {
        if (!mine || observer || !canWrite) return
        val l=asked() ?: return
        val ln=l.optInt("n",-1)
        val teams=l.child("teams").toString()
        if(seatsAway().isNotEmpty()) {
            if(againWait?.first!=ln)againWait=ln to teams
            return
        }
        // other teams than were waited with: the host presses START
        val waited=againWait?.takeIf { it.first==ln }
        againWait=null
        againFor=ln
        if(waited!=null && waited.second!=teams)return
        scope.launch { startAgain() }
    }
    /** The host takes whoever left the pitch for good off the teams, between matches (the web's
     *  pruneLater): their seat is free again, and never the computer's. */
    private fun pruneLater() {
        pruning?.cancel()
        pruning=scope.launch {
            delay(300)
            if(left || n!=0 || !mine)return@launch
            while(!canWrite) { if(left || !connected || n!=0)return@launch; delay(50) }
            val next=call("pruneTeams",obj("doc" to doc,"present" to JSONArray(members.objects().map { it.str("id") }))) as? JSONObject ?: return@launch
            if(mine && next.child("teams").toString()!=doc.child("teams").toString())
                write(obj("t" to "set","base" to version,"doc" to next))
        }
    }
    private var pruning:Job?=null
    /** What refused the last start, said until a seat empties. */
    private var startRefusal=""
    /** A start was refused and its seats are as they were: the host may try it again. */
    val startRefused get()=startRefusal.isNotEmpty() && status==startRefusal
    fun start(clock: JSONObject) {
        if (!mine || !canWrite) return
        if(!modeAccess() && modePitch)return say(ModePitch.PAUSED)
        val lua=newest
        val mm=checkNotNull(lua.minor)
        val lineup=callOn(lua,"lineup",obj("doc" to doc,"members" to members,"engine" to mm)) as? JSONObject
            ?: return say(CHOOSE_SIDE)
        val asPlayers=callOn(lua,"speakAs",obj("members" to members,"engine" to mm))
        val args=obj("doc" to doc,"players" to lineup.get("players"),"members" to asPlayers,"host" to member,"lenient" to false)
        val check=callOn(lua,"startCheck",args) as JSONObject
        if (!check.optBoolean("ok")) {startRefusal=check.str("text",EngineWords.NO_SHARED_ENGINE);return say(startRefusal)}
        val setup=callOn(lua,"matchOptions",obj("doc" to doc,"lineup" to lineup,"seed" to Random.nextInt(Int.MAX_VALUE),"start" to clock)) as JSONObject
        for(side in listOf("A","B")) {
            if(lineup.child("players").items(side).size>1){
                val team=lua.call("names.roll",obj("kind" to "team","seed" to Random.nextInt(Int.MAX_VALUE)))
                setup.child("teams").child(side).put("name",teamName(side) ?: team.getString("text"))
            }
        }
        // both sides throw to go on one count, and the pitch keeps each baton until both are in
        setup.put("togoTogether",true)
        lua.call("new",setup.put("mode","match"))
        val initial=lua.call("snapshotWithHash")
        val next=callOn(lua,"startMatch",args.put("setup",setup).put("cpu",lineup.opt("cpu"))
            .put("snap",initial.str("snap")).put("hash",initial.str("hash"))) as? JSONObject ?: return say("Cannot start yet.")
        val m=next.getJSONObject("match")
        val header=obj("n" to m.get("n"),"players" to m.get("players"),"cpu" to m.opt("cpu"),
            "host" to member,"engine" to m.get("engine"))
        val meta=obj("v" to 1,"setup" to setup,"engine" to m.get("engine"),"version" to lua.version,
            "players" to m.get("players"),"cpu" to m.opt("cpu"))
        write(obj("t" to "start","base" to version,"doc" to next.put("match",header),
            "n" to header.get("n"),"h" to initial.str("hash"),"snap" to initial.str("snap"),"meta" to meta).also {
            // each lane's member; a bot's is null
            if(race)it.put("lanes",JSONObject().apply {
                val players=m.child("players")
                for(lane in ModePitch.sidesIn(players))put(lane,players.items(lane).first().let {p->if(p.optBoolean("cpu"))JSONObject.NULL else p.str("id")})
            })
        })
    }
    /** The computers that would fill a race's empty lanes now, as START names them. */
    fun computers():List<JSONObject> {
        if(!race || doc.length()==0)return emptyList()
        val players=(runCatching {call("lineup",obj("doc" to doc,"members" to members))}.getOrNull() as? JSONObject)?.child("players") ?: return emptyList()
        return ModePitch.sidesIn(players).flatMap(players::items).filter {it.optBoolean("cpu")}
    }
    /** Each bot's name by its seat, as START would name it now (the web's `seatName`). */
    fun seatNames():Map<String,String> {
        val players=(runCatching {call("lineup",obj("doc" to doc,"members" to members))}.getOrNull() as? JSONObject)?.child("players") ?: return emptyMap()
        return listOf("A","B").flatMap(players::items).filter {it.optBoolean("cpu")}.associate {it.str("id") to it.str("name")}
    }
    /** PLAY in a race: whoever has a place and is not here gives it up (the pitch starts a race only with every
     *  racer connected), and may be back for the next (the web's startHall). */
    suspend fun startRace(clock:()->JSONObject) {
        suspend fun answered()=withTimeoutOrNull(12_000) {while(!canWrite && connected)delay(30);true}==true
        startRefusal=""
        if(status==ModePitch.NOT_STARTED)say("")
        repeat(3) {
            if(!mine || n!=0 || !answered())return
            if(seatsAway().isNotEmpty()) {
                edit("pruneTeams",obj("present" to JSONArray(members.objects().filter {it.optBoolean("connected")}.map {it.str("id")})))
                if(!answered() || n!=0)return
            }
            start(clock())
            if(!answered() || n!=0 || seatsAway().isEmpty())return
        }
    }
    /** Whether the person whose lane it is has gone from the pitch, for their tile. */
    fun laneAway(lane:String):Boolean {
        val p=match.child("players").items(lane).firstOrNull() ?: return false
        return many && n>0 && !p.optBoolean("cpu") && members.objects().find {it.str("id")==p.str("id")}?.optBoolean("connected")!=true
    }
    /** This player's own action, already played on the board (a baton of the throw to go only when it comes back). */
    fun act(action: JSONObject,hash: String="") {
        if(observer || n==0)return
        if(race) {
            require(action.str(if(action.str("type")=="resign")"side" else "lane")==playingSide)
            return post(Own(frame(action)))
        }
        val together=action.str("type") in TOGO
        // the line dropped while the throw was computed: it waits for the join already on its way, or for the
        // state asked for meanwhile. Otherwise the engine has an action the pitch will never get: the next
        // join takes the whole match
        val waits=if(resyncing)own.none {!it.held} else !connected && held && own.isEmpty()
        if(stopped)return // in use elsewhere, or taken off: only the player joins again
        if(!canWrite && !waits) { held=false; return connect() }
        post(Own(frame(action).put("seq",seq+1),seq+1,hash,together))
        if(together)controls()
    }
    private fun frame(a:JSONObject)=obj("t" to "act","id" to UUID.randomUUID().toString(),"n" to n,"a" to a,"c" to api.client)
    private fun post(it:Own) {
        own+=it
        if(connected && !resyncing)send(it.frame)
        update()
    }
    /** The throw to go's count as the pitch has it: [left] the milliseconds to GO, null while somebody is awaited,
     *  and the sides whose baton is in. */
    data class Togo(val round:Int?,val left:Long?,val held:List<String>)
    val togo:Togo? get() {
        if(n==0 || oldMatch)return null
        val t=head.optJSONObject("togo") ?: return Togo(null,null,emptyList())
        val left=if(t.isNull("at") || offset==Long.MIN_VALUE)null else t.getLong("at")-offset-clock()
        return Togo(t.optInt("round"),left,t.ids("held"))
    }
    /**
     * The throw changed in Settings: told to the pitch with `me`, so every seat in the lobby
     * shows it. While a match this member plays runs the pitch keeps the seat's level (server
     * 40); the app does not offer the change then (PitchSocial.THROW_LOCKED).
     */
    fun setThrow(next: String) {
        if (next==level) return
        level=next
        if (connected) send(obj("t" to "me","me" to obj("throw" to if (next=="standard") JSONObject.NULL else next)))
    }
    private var nextCard=0L
    fun refreshCard() {
        if(connected && api.signedIn) {
            nextCard=System.currentTimeMillis()+10_000
            card=null
            connect() // a join carries a fresh card with every purchase
        }
    }
    // The aim of whoever throws, seen by everybody on the pitch (PROTOCOL.md 5 "cast", the web's src/net/aim.js).
    private val aimOut=AimSender()
    private val aimIn=AimBuffer()
    /** Another player's aim came in. */
    var onAim: ()->Unit = {}
    /** Their aim as it is to be drawn now, and whether there is more of it to come. */
    fun aimNow()=aimIn.at(clock().toDouble())
    val aimComes get()=aimIn.moving(clock().toDouble())
    /** This player's aim to the others; [release]: as it stood when the throw went, which nobody misses. */
    fun castAim(state:JSONObject?,release:Boolean=false) {
        if(observer || race || !connected || n==0)return
        aimOut.sample(state,clock().toDouble(),release)?.let {
            socket?.send(obj("t" to "cast","d" to it).apply {if(release)put("all",true)}.toString())
        }
        if(release)aimOut.reset()
    }
    fun emote(id: String) { if (api.signedIn && connected) send(obj("t" to "emote","id" to id)) }
    // An acknowledgement can arrive while the engine is still showing
    // the local throw. Re-evaluate the actor once playback releases the engine.
    private var controlsDue=false
    fun playbackFinished() {
        if (controlsDue && connected && available()) {
            controls()
            controlChanged()
        }
        // the next action waiting behind the playback, at once rather than on the next poll
        if (inbound.isNotEmpty() && available()) drain()
    }
    private fun controls() {
        controlsDue=false
        if (n==0 || oldMatch) return
        val engine=matchEngine ?: return
        val need=engine.call("need")
        // the pitch throws for the bots, whoever is host
        val control=(if(race)obj("sides" to JSONArray(listOfNotNull(playingSide)))
            else if (observer) obj("sides" to JSONArray()) else
            call("controlFor",obj("ctx" to context(),"me" to member,"need" to need)) as JSONObject)
            .put("cpu",false).put("served",true).put("me",member)
        engine.call("setControl",control)
        controlsSomething=(control.optJSONArray("sides")?.length() ?: 0)>0
        shown=!observer && runCatching { permission() }.getOrDefault(false)
        holds="${control.optJSONArray("sides")} $shown"
        away=runCatching { awayNow(need) }.getOrNull()
        turn=runCatching { turnNow(need) }.getOrNull()
        // Each racer has a pitch of their own and throws from A's end of it, on lane B too
        // (the web's applySideView takes the thrower's side).
        engine.look(if(race)"A" else viewSide(control,need,shown),"tv")
    }
    /** Every action of this match as this device saw it, for its replay (the web's replayHere). */
    private val played=mutableListOf<JSONObject>()
    private fun keep(f:JSONObject) {played+=obj("a" to f.opt("a"),"h" to f.opt("h"),"ts" to f.opt("ts"))}
    /** The finished match from its first action, or null when any of it is missing. */
    val replay:JSONObject? get() {
        val meta=start.child("meta")
        val engine=match.str("engine").ifEmpty {meta.str("engine")}
        if(race || oldMatch || n==0 || start.optInt("n")!=n || engine.isEmpty() || start.str("snap").isEmpty() || played.isEmpty() || played.size!=seq)return null
        return obj("engine" to engine,"start" to start.str("snap"),"h0" to start.opt("h0"),"log" to JSONArray(played),"names" to "check")
    }
    /** After a replay the board holds another state than the match: made again from the pitch's. */
    fun showAgain() {
        if(n==0 || stopped)return
        if(connected)return resync()
        held=false // the join asks for the whole match, not for what came after this board
        connect()
    }
    /** The next action of the match as the pitch numbered it. False when the whole match is asked for instead. */
    private fun take(f:JSONObject):Boolean {
        if(f.optInt("n")!=n)return again()
        val at=f.optInt("seq")
        if(oldMatch) { seq=maxOf(seq,at); return true }
        if(race)return takeLane(f)
        if(at<=seq)return true
        if(at!=seq+1)return again()
        val engine=matchEngine ?: return again()
        val action=f.child("a")
        val id=f.str("id")
        own.firstOrNull {it.id==id}?.let {mine->
            own-=mine
            if(!mine.unplayed)return confirm(mine,at,f)
        }
        // the board holds an action the pitch took another in the place of
        if(own.any {!it.unplayed}) { own.clear(); return again() }
        val from=f.str("m")
        val result=if(f.optBoolean("srv") || from.isEmpty())engine.call("apply",action)
            else engine.call("applyFrom",obj("a" to action,"from" to from,"ctx" to obj("host" to from),"check" to false))
        if(!result.optBoolean("ok") || engine.call("hash").str("hash")!=f.str("h"))return again()
        passed(f,at)
        controls()
        onMove(result,action)
        return true
    }
    private fun again():Boolean { resync(); return false }
    private fun passed(f:JSONObject,at:Int) {
        seq=at
        keep(f)
        // its count is over, and the next round's comes with a `togo` of its own: the last one's GO
        // is long past, and a baton swung to it misses
        val need=matchEngine?.call("need")
        val round=need?.takeIf {it.str("kind")=="togo"}?.optInt("round")
        if(head.optJSONObject("togo")?.optInt("round")!=round)head.remove("togo")
        own.removeAll {it.unplayed && it.action.optInt("round")!=round}
    }
    /** This player's own action has its place: the board already shows it, unless the two do not agree. */
    private fun confirm(mine:Own,at:Int,f:JSONObject):Boolean {
        if(at!=mine.seq || f.str("h")!=mine.hash)return again()
        passed(obj("a" to mine.action,"h" to mine.hash,"ts" to f.opt("ts")),at)
        if (available()) controls() else controlsDue=true
        return true
    }
    /** A race's: every lane's actions come in the one order, with what the engine needs to show them. */
    private fun takeLane(f:JSONObject):Boolean {
        own.removeAll {it.id==f.str("id")}
        val at=f.optInt("seq")
        if(at<=seq)return true
        if(at!=seq+1)return again()
        val engine=matchEngine ?: return again()
        val args=obj()
        for(key in listOf("a","lane","state","last","landing","nextAt","events"))if(f.has(key))args.put(key,f.get(key))
        val result=runCatching {engine.call("take",args)}.getOrNull() ?: return again()
        if(result.has("ok") && !result.optBoolean("ok"))return again()
        seq=at
        if(f.optBoolean("over")) {
            // the end is one for all: a device that has another takes the pitch's
            if(result.optBoolean("held"))engine.call("finish")
            if(f.str("h").isNotEmpty() && engine.call("hash").str("hash")!=f.str("h"))return again()
            head.put("over",true)
            controls()
        }
        onMove(result,f.child("a"))
        return true
    }
    /** The pitch did not take [mine]: a lane goes back to how the pitch has it, a turn to the whole match. */
    private fun refuse(mine:Own,f:JSONObject) {
        own-=mine
        val why=f.str("why").ifEmpty {f.str("code")}
        refused=obj("id" to mine.id,"why" to why)
        // a match that ended meanwhile needs no word: its end is what the player sees
        val resigned=resignation(mine.action) && why !in listOf("over","match","no-match")
        val lane=f.str("lane")
        val back=race && lane.isNotEmpty() && f.opt("state") is String &&
            runCatching {matchEngine?.call("take",obj("lane" to lane,"state" to f.str("state"),"reset" to true))}.getOrNull()
                ?.let {it.optBoolean("ok",true)}==true
        if(back)controlChanged() else { own.clear(); resync() }
        if(resigned)resignRefused()
    }
    private fun say(message: String) { status=message; update() }
    /**
     * The match as the pitch has it, on the board: its state at [head]'s seq. The names in it are held to the
     * engine's rules and to the match's own players, whoever wrote it.
     */
    private fun install(snap:String) {
        val meta=head.optJSONObject("meta") ?: start.child("meta")
        // the match's own engine; one this build does not carry is shown, never played
        val mm=EngineCatalog.majorMinor(match.str("engine").ifEmpty { meta.str("engine") })
        if(mm==null || mm!=newest.minor) {
            matchEngine=null; oldAt=n; own.clear(); seq=head.optInt("seq"); held=true
            status=EngineWords.OLD_MATCH
            return
        }
        val engine=newest
        val players=match.child("players")
        val known=ModePitch.sidesIn(players).flatMap(players::items).map { it.str("name") }
        val report=engine.call("names.check",obj("snap" to snap))
        require(report.optBoolean("allowed") && report.items("names").all { !it.optBoolean("typed") || it.str("text") in known })
        engine.call("restore",obj("snap" to snap,"strict" to true))
        if(modePitch && !mode.validNeed(engine.call("need").child("variant")))return stop(ModePitch.UPDATE)
        matchEngine=engine
        seq=head.optInt("seq")
        if(seq==0)played.clear()
        if(race)raceAt=head.getLong("at")
        held=true
        aimIn.clear(); aimOut.reset()
        controls()
        replayOwn(engine)
        // whose turn it is waits for this member's own unanswered action, which may just have gone
        controls()
        installed()
    }
    /** This member's unanswered actions, on the match just installed: those still to come are played on the board
     *  again and sent again, unchanged; what the pitch has, or can no longer take, is let go. */
    private fun replayOwn(engine:Lua) {
        val waiting=own.toList()
        own.clear()
        val need=engine.call("need")
        for(mine in waiting) {
            if(mine.frame.optInt("n")!=n)continue
            if(mine.unplayed) {
                val side=mine.action.str("side")
                if(need.str("kind")!="togo" || need.optInt("round")!=mine.action.optInt("round",need.optInt("round")) ||
                    side in head.child("togo").ids("held") && !mine.held)continue
            } else if(race) {
                // one the pitch's state has already is refused, being before what it has
                if(head.optBoolean("over") || !engine.call("apply",mine.action).optBoolean("ok"))continue
            } else {
                if(mine.seq!=seq+1 || !engine.call("applyFrom",obj("a" to mine.action,"from" to member,"ctx" to context(),"check" to true)).optBoolean("ok"))continue
                if(engine.call("hash").str("hash")!=mine.hash) { resync(); return }
            }
            own+=mine
        }
        own.forEach {send(it.frame)}
    }
    private var raceAt=0L
    private var offset=Long.MIN_VALUE
    private var dismissedClaim:TurnClaim?=null
    private fun settledTurn()=modePitch && !race && canWrite && !oldMatch && available() && inbound.isEmpty() && n>0
    private fun serverNow()=if(offset==Long.MIN_VALUE)0L else clock()+offset
    fun offeredClaim():TurnClaim? {
        if(!settledTurn())return null
        return TurnClaim.offered(mode,observer,playingSide,n,seq,head)?.takeUnless {it==dismissedClaim}
    }
    fun untilClaim(claim:TurnClaim)=(claim.at-serverNow()).coerceAtLeast(0)
    fun claimStillDue(claim:TurnClaim):Boolean {
        if(claim!=offeredClaim() || untilClaim(claim)>0)return false
        val engine=matchEngine ?: return false
        val need=engine.call("need")
        return claim.due(serverNow(),need) && claim.canEnd(need,serverNow(),engine.call("snapshotWithHash").str("snap"))
    }
    fun waitForTurn(claim:TurnClaim) { dismissedClaim=claim }
    fun checkTurn(number:Int,atSeq:Int) {
        if(settledTurn() && number==n && atSeq==seq && !observer && !head.has("claim"))resync()
    }
    fun endForAbsence(claim:TurnClaim):Boolean {
        if(claim!=offeredClaim())return false
        val engine=matchEngine ?: return false
        val action=claim.action(engines as? EngineCatalog ?: return false,engine,serverNow()) ?: return false
        dismissedClaim=claim
        // played here when the pitch has taken it: a move of theirs may still come first
        post(Own(frame(action).put("seq",seq+1).put("claim",true),seq+1,unplayed=true))
        return true
    }

    fun raceMillis()=if(race && offset!=Long.MIN_VALUE && raceAt>0)clock()+offset-raceAt-3000 else -3000L

    private fun receive(f: JSONObject) {
        val type=f.str("t")
        if((f.opt("ts") as? Number)!=null)offset=maxOf(offset,f.getLong("ts")-heardAt)
        if (type in listOf("joined","state")) {
            if (type=="joined") {
                asksPin=null
                paymentMade=f.optLong("made").takeIf { it>0 }
                retriedCard=false
                // A seat is its account's, on another device too.
                if(!observer)f.str("you").takeIf { it.isNotBlank() && it!=member }?.let {
                    member=it
                    api.vault.put(memberKey,it)
                }
            }
            f.str("key").takeIf { it.isNotEmpty() }?.let { api.vault.put("$memberKey.key",it) }
            serial=f.optInt("s"); version=f.optInt("v",version); members=f.getJSONArray("members")
            host=f.str("host"); connected=true; joinedAt=clock(); status=""; resyncing=false
            Crumbs.add("net","open")
            // the document comes only when the version this client holds is not the current one
            if (f.has("doc")) doc=f.optJSONObject("doc") ?: obj()
            if(!validRoom())return stop(ModePitch.UPDATE)
            val m=f.optJSONObject("match")
            m?.optInt("n")?.takeIf { it>0 }?.let { matchN=it }
            sent=null;seating=-1
            // another game came while the line was down: it is followed before its match is opened
            followGame()
            if(m==null || n==0) {
                head=obj(); own.clear(); held=true
            } else if(held && !m.optBoolean("full",true) && m.optInt("n")==n) {
                // a resume (PROTOCOL.md 7): the actions missed, then every one of this member's not yet answered again
                head=m
                val togo=m.optJSONObject("togo")
                if(m.items("acts").all(::take)) {
                    // the count is as of now, and the actions on the way to it each let it go
                    val need=matchEngine?.call("need")
                    if(togo!=null && need?.str("kind")=="togo" && need.optInt("round")==togo.optInt("round"))head.put("togo",togo)
                    own.forEach {send(it.frame)}
                    controls(); controlChanged()
                }
            } else {
                head=m
                if(start.optInt("n")!=n)start=obj("n" to n,"h0" to m.opt("h0"),"meta" to m.opt("meta"))
                install(m.str("snap"))
            }
            // a PLAY AGAIN asked while this host was away is answered on its return
            if (n==0) checkAgain()
            lobbyChanged()
            update()
            return
        }
        if (type in listOf("member","left","host","doc","start","act","togo","ok") && f.has("s")) {
            // a resync is out: nothing stamped is taken until its state comes (PROTOCOL.md 5 resync)
            if (resyncing) return
            val stamp=f.optInt("s")
            if (stamp<=serial) {
                // an answer to an action sent again (`dup`) comes stamped from before, and a racer's
                // own action comes twice, as its answer and as everybody's
                if (type!="ok" && !(type=="act" && race)) return
            } else if (stamp!=serial+1) return resync()
            else serial++
        }
        when(type) {
            "member","left","host" -> {
                val m=f.child("member")
                val id=if(type=="left") f.str("id") else m.str("id")
                host=f.str("host",host)
                members=JSONArray(members.objects().filter { it.str("id")!=id }+listOfNotNull(m.takeIf { type=="member" }))
                if (n>0) {
                    // a watcher who comes in is no reason to take the swing out of a player's hand
                    val before=holds
                    controls()
                    if(holds==before)rosterChanged() else controlChanged()
                }
                // the host handed on while a PLAY AGAIN waits: the new host answers it
                if (n==0) checkAgain()
                if (type=="left") pruneLater()
            }
            "togo" -> if(f.optInt("n")==n) { head.put("togo",f); controls(); controlChanged() }
            "ok","start","doc" -> {
                if(type=="ok" && f.str("re")=="act") { answered(f); update(); return }
                val packet=if (type=="ok") {
                    val msg=sent ?: return
                    if (msg.str("id")!=f.str("id")) return
                    sent=null; msg
                } else f
                version=f.optInt("v",version)
                if (packet.has("doc")) { doc=packet.getJSONObject("doc");if(status==CHOOSE_SIDE)status="" }
                if(!validRoom())return stop(ModePitch.UPDATE)
                followGame()
                if (packet.str("t")!="start") checkAgain()
                unready()
                if (packet.str("t")=="set") lastWrite=obj("landed" to true)
                if (packet.str("t")=="start") {
                    matchN=packet.optInt("n",matchN)
                    own.clear()
                    start=obj("n" to n,"snap" to packet.str("snap"),"h0" to packet.str("h"),"meta" to packet.child("meta"))
                    head=obj("n" to n,"h" to packet.str("h"),"seq" to 0,"at" to f.opt("ts"),"meta" to packet.opt("meta"))
                    status="" // what refused an earlier start is over
                    install(packet.str("snap"))
                }
            }
            "no" -> { doc=f.child("doc"); version=f.optInt("v"); sent=null
                if(!validRoom())return stop(ModePitch.UPDATE)
                // a place taken by itself is asked again on the new document, with nothing said
                val again=editing;editing=null
                if(again!=null && again.third<EDIT_TRIES)edit(again.first,again.second,again.third+1)
                else if(seating<0)status="The pitch changed. Try again."
            }
            "refused" -> {
                own.find {it.id==f.str("id")}?.let {refuse(it,f)}
                return
            }
            "act" -> if (!take(f)) return
            "house" -> onHouse(f.str("go"))
            "emote" -> onEmote(f.str("id"),if(members.objects().find {it.str("id")==f.str("m")}?.str("role")=="observer") "spectator" else "opponent",f.str("m"))
            "error" -> {
                if(f.str("re")=="cast")return // too many at once: the next goes when it may
                own.find {it.id==f.str("id")}?.takeIf {f.str("code") !in listOf("replaced","update")}?.let {mine->
                    if(f.str("code")!="rate")return refuse(mine,f)
                    // past the pitch's budget: the same again in a moment
                    val epoch=generation
                    rateUntil=clock()+RATE_WAIT
                    scope.launch {delay(RATE_WAIT);if(epoch==generation && !left && mine in own)socket?.send(mine.frame.toString())}
                    return
                }
                if(connected && f.str("code")=="rate" && f.str("re").isEmpty()) {
                    // past the budget for messages the pitch drops them and does not say which: all of
                    // them again in a moment (one it had all the same is only answered again). It says so
                    // once, so a throw made after this word may be dropped with nothing more said
                    val epoch=generation
                    rateUntil=clock()+RATE_WAIT
                    val waits=resyncing || own.any {!it.held}
                    scope.launch {
                        delay(RATE_WAIT)
                        if(epoch!=generation || left)return@launch
                        if(resyncing)send(obj("t" to "resync")) else own.filter {!it.held}.forEach {send(it.frame)}
                    }
                    if(waits)return
                }
                if(f.str("re")=="emote") {
                    if(f.str("code") in listOf("no-card","not-owned") && System.currentTimeMillis()>=nextCard)refreshCard()
                    return // never clear an unrelated throw in flight
                }
                if (f.str("code")=="bad-key" && !renewed) {
                    // the key this member was given is not the pitch's: a new member, joined again on this socket
                    renewed=true
                    member=UUID.randomUUID().toString()
                    api.vault.put(memberKey,member)
                    api.vault.put("$memberKey.key",null)
                    joinAgain()
                    return
                }
                if (f.str("code")=="elsewhere") {
                    // the account went to another device: a watcher keeps watching without the card
                    if (observer && connected) return
                    sent=null
                    return inUseElsewhere()
                }
                // a start the pitch refused leaves everyone in the lobby, which says why
                val unstarted=when {
                    !connected || f.str("re")!="start" || f.str("code") in listOf("replaced","fixed","update") -> null
                    else -> ModePitch.startRefused(f.str("code")) ?: ModePitch.NOT_STARTED
                }
                if(unstarted!=null) {
                    sent=null
                    return say(unstarted)
                }
                asksPin=f.takeIf {it.str("code")=="pin" && !connected}
                if(asksPin!=null) {
                    pinWait=if(f.str("why")=="wait")clock()+f.optLong("retry",600_000L) else 0
                    return stop(ModePitch.PIN)
                }
                if(!connected && f.str("code")=="variant") {
                    if(!retriedCard && f.str("why") in listOf("expired","invalid","off")) {
                        retriedCard=true
                        return connect()
                    }
                    return stop(when(f.str("why")) {"account"->ModePitch.PAUSED;"other"->ModePitch.UPDATE;else->ModePitch.NO_CARD})
                }
                if (sent?.str("t")=="set") lastWrite=obj("landed" to false,"error" to f.str("code"))
                sent=null
                if (f.str("re")=="join" || !connected || f.str("code") in listOf("replaced","update"))
                    return stop(f.str("code"),f.str("why"),refusal(f.str("code"),f.str("why")))
                status=refusal(f.str("code"),f.str("why"))
            }
        }
        lobbyChanged()
        update()
    }
    /** What a refusal says to the player, in the web's words: never the server's code. */
    private fun refusal(code:String,why:String)=when(code) {
        "pin" -> ModePitch.PIN
        "no-pitch","faded","bad-pitch" -> "This pitch is gone."
        "full" -> "This pitch is full"
        "replaced" -> if(why=="kicked")"The host took you off this pitch." else "Open somewhere else"
        "update" -> ModePitch.UPDATE
        "rate" -> "Too many sent at once. Try again in a moment."
        else -> "That didn't work. Try again."
    }
    private fun answered(f:JSONObject) {
        val mine=own.find {it.id==f.str("id")} ?: return
        if(f.optBoolean("held")) { mine.held=true; controls(); controlChanged(); return }
        // a race's own comes as everybody's does, too: that one counts
        if(race) { own-=mine; return }
        if(!f.has("seq") || !f.has("h") || mine.unplayed && f.optBoolean("dup")) { own-=mine; resync(); return }
        // the last baton in, or a claim: the match's now, and played here as the others are
        take(obj("n" to n,"seq" to f.opt("seq"),"id" to mine.id,"m" to member,"a" to mine.action,"h" to f.opt("h"),"ts" to f.opt("ts")))
    }
    private fun validRoom()=doc.length()==0 || KubbMode.of(doc)!=null

    /** The host picked another game for everybody here: the same pitch, its board and lobby those of the new one
     *  (the web's followGame). Somebody who had given up their place sits this one out too. */
    private fun followGame() {
        if(doc.length()==0)return
        val was=playing
        playing=mode
        if(was==null || was==mode)return
        val side=call("sideOf",obj("doc" to doc,"id" to member)) is String
        placed=(placed || doc.optInt("n")>0) && !observer && !welcoming() && !side
        onGame(mode)
    }
    /** Who here cannot come along to another game: their app follows none. By name. */
    fun leftBehind()=members.objects().filter {it.optBoolean("connected") && it.str("id")!=member && !it.optBoolean("any")}
        .map {nameOf(it.str("id"))}
    /** The host picks the next game for everybody here, between two matches or after one ([win], who won it). */
    fun playNext(next:KubbMode,scene:String?=null,win:String?=null):Boolean {
        if(!canWrite || !mine || n>0 && !oldMatch && !finished())return false
        var d=doc
        if(n>0)d=call("backToLobby",obj("doc" to d,"n" to n,"win" to win?.ifEmpty {null},"again" to false)) as? JSONObject ?: return false
        d=call("setGame",obj("doc" to d,"game" to obj("variant" to next.id,"game" to next.game,"scene" to scene))) as? JSONObject ?: return false
        write(obj("t" to "set","base" to version,"doc" to d))
        return true
    }

    /** Whoever comes to play a mode's game has a place on the side with fewer people, the first when level, once a
     *  visit; from then on it is theirs to change. The one who made the pitch sets its options in the same write. */
    private fun fillSeat() {
        if(observer || !modePitch || !canWrite || n!=0 || welcoming() || placed || seating==version)return
        if(!modeAccess()) { status=ModePitch.PAUSED;return }
        val lobby=call("lobbyOf",obj("doc" to doc)) as? JSONObject ?: return
        val teams=lobby.child("teams")
        val a=teams.ids("A");val b=teams.ids("B")
        if(member in a || member in b) { placed=true;seating=-1;return }
        val side=if(b.size<a.size)"B" else "A"
        if((if(side=="A")a else b).size>=ModePitch.SEATS)return
        var next=call("joinTeam",obj("doc" to doc,"id" to member,"side" to side)) as? JSONObject ?: return
        if(mine && lobby.optInt("n")==0)invite?.options(mode)?.let {
            next=call("setOptions",it.put("doc",next)) as? JSONObject ?: next
        }
        seating=version
        write(obj("t" to "set","base" to version,"doc" to next))
    }

    /** In the lobby: an old match's words cleared, and the place of whoever came to play. */
    private fun lobbyChanged() {
        if (n!=0) return
        if (status==EngineWords.OLD_MATCH) status=""
        fillSeat()
    }
    private companion object {
        /** What a side does in a throw to go: the pitch keeps it until the other side's is in. */
        val TOGO=setOf("togo","togoMiss")
        /** A card this near its end is asked for again. */
        private const val CARD_SPARE=5*60_000L
        /** What the pitch closes with when this player is here on another device, or was taken off it. */
        private const val REPLACED=4001
        /** After the pitch's word that too much was sent, before it goes again. */
        private const val RATE_WAIT=1000L
    }
}
