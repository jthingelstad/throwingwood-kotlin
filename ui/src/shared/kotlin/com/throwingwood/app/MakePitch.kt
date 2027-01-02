package com.throwingwood.app

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import com.throwingwood.engine.*
import com.throwingwood.pitch.*
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

// Making a pitch, as the web's card (src/ui/make-pitch.ts): a name, who can find it and a PIN. A pitch
// is where people play: what they play there and its scene are picked on it, game by game. Hosting
// takes an account; a guest joins with a link.

/** What the maker has chosen so far. It outlives the page: signing in, or the lesson a first host is given, comes between. */
class PitchDraft {
    var name by mutableStateOf("")
    var mode by mutableStateOf("invite")
    var point by mutableStateOf<JSONObject?>(null)
    var town by mutableStateOf<JSONObject?>(null)
    var locked by mutableStateOf(false)
    var pin by mutableStateOf("")
    var said by mutableStateOf("")
    var refused by mutableStateOf("")
    /** Counts them, so the same refusal twice moves the card twice. */
    var refusals by mutableStateOf(0)
    fun refuseName(words:String) {refused=words;refusals++}
    var offers by mutableStateOf(emptyList<String>())
    var busy by mutableStateOf(false)
    /** Made to play a friend: its link is sent next. */
    var invite=false
}
/** What a player on the way to a pitch does there first: picks one of [games], and sends the link when they
 *  came to play a friend. */
internal class Coming(val games:List<KubbMode>,val invite:Boolean)

/** NEW PITCH. */
fun Game.newPitch() {
    draft=PitchDraft()
    push(Page.MAKE)
}
/** The games of the mode Home is at that can be played now. */
private fun Game.gamesHere()=homeMode.games.filter {it==KubbMode.KUBB || modeAccess(it)}

/** PLAY A FRIEND: they come to this player's own Backyard, with the mode Home is at. */
internal fun Game.playFriend() {
    val games=gamesHere()
    if(games.isEmpty())return notice(ModePitch.PAUSED,"","friend")
    onlineRefusal()?.let {error=it;return}
    if(!signed)return friendSignIn()
    runTask {
        val from=page
        val yard=try {api.home.backyard()} catch(e:CancellationException) {throw e} catch(_:Exception) {
            if(page==from)notice("Your Backyard didn't open","Check your connection, then try again.","friend","TRY AGAIN") {playFriend()}
            return@runTask
        }
        if(page!=from)return@runTask
        val code=yard?.str("code").orEmpty()
        // no player card, so no Backyard: a pitch of its own
        if(!Transport.validCode(code)) {newPitch();draft.invite=true}
        else goTo(checkNotNull(yard),games,invite=true)
    }
}
/** A guest asked to host: an account does, and their friends need none. */
private fun Game.friendSignIn()=if(accounts && enabled("accounts"))
    notice("Play a friend","Sign in to invite friends. They don't need an account.","friend","SIGN IN") {push(Page.ACCOUNT)}
    else notice("Play a friend","Sign in to invite friends. They don't need an account.","friend")
/** A few words over the page, HOME, and [act]. */
internal fun Game.notice(title:String,text:String,id:String,act:String="",go:()->Unit={})=show(phrases(title)) {
    val tx=LocalPhrases.current
    Heading(tx(title),28,Modifier.padding(end=30.dp).semantics {heading()})
    if(text.isNotEmpty())Copy(tx(text),Modifier.padding(top=8.dp))
    CardFoot(tx("HOME"),"$id-home",{over=null}) {if(act.isNotEmpty())FootButton(tx(act),"$id-go") {over=null;go()}}
}
/** Into this player's own pitch, new or their Backyard, with what to do there. */
internal fun Game.goTo(record:JSONObject,games:List<KubbMode>,pin:String="",invite:Boolean=false) {
    val first=games.firstOrNull() ?: KubbMode.KUBB
    detail=record
    join(record.getString("code"),pin=pin,make=true,
        invite=localGames?.let {ModePitch(accountId,first,it.innings,it.computers)})
    if(pitch?.code==record.str("code"))coming=Coming(games,invite)
}
/** In the lobby of the pitch they were on the way to: the game they came for, then the link when nobody is there. */
internal fun Game.arrived(r:Pitch) {
    val c=coming ?: return
    if(!r.live || r.welcoming() || page!=Page.LOBBY)return
    coming=null
    fun link() {if(c.invite && r.members.objects().none {it.optBoolean("connected") && it.str("id")!=r.you})inviting=true}
    if(!r.mine || r.observer || r.n!=0)return link()
    if(c.games.size>1)return pickGame(c.games) {r.playNext(it,scene=sceneFor(it));link()}
    c.games.firstOrNull()?.takeIf {it!=r.mode}?.let {r.playNext(it,scene=sceneFor(it))}
    link()
}

private const val BAD_PIN="A PIN is four numbers. Or turn it off."
private const val NAMELESS="Names can't be checked right now. Leave it empty and the pitch will use its tag."
private const val UNREACHED="Couldn't reach the server. Check the connection and try again."
private const val NOT_MADE="Couldn't make the pitch. Try again."
private const val NO_POINT="Set where it is: use your location or pick a town."
private val makeWords=mapOf(
    "make-signed-out" to "You were signed out. Sign in again to make this pitch.","signed-out" to "You were signed out. Sign in again to make this pitch.",
    "make-failed" to NOT_MADE,"access" to NOT_MADE,"bad-pin" to BAD_PIN,"bad-point" to NO_POINT,
    "slow-down" to "Too many new pitches from here. Try again in a while.")

/** The page: the card over the picked scene's pitch, its foot always in view. */
@Composable internal fun MakePitch(g:Game) {
    ClearOfBars(g)
    Ground(g,g.backyard.scene)
    Box(Modifier.fillMaxSize().background(Color(0x7316130f)).safeDrawingPadding().imePadding().padding(start=14.dp,top=10.dp,end=18.dp,bottom=14.dp),Alignment.TopCenter) {
        Column(Modifier.widthIn(max=480.dp).fillMaxWidth().appear().plateShadow(8,5).outline(Paper)) {MakeCard(g,g.draft)}
    }
}
@Composable private fun ColumnScope.MakeCard(g:Game,d:PitchDraft) {
    val tx=LocalPhrases.current
    if(!g.signed)return SignInToMake(g)
    val typed=g.enabled("typedNames")
    val shape=remember(d.name,typed) {if(!typed || d.name.isBlank())null else g.engine.call("names.typed",obj("kind" to "pitch","text" to d.name))}
    fun nameWord(why:String)=if(why=="unavailable" || why=="off")NAMELESS else nameWords[why] ?: UNKIND
    fun make() {
        if(d.busy)return
        d.said=""
        val pin=if(d.locked)d.pin else ""
        if(d.locked && pin.length!=4) {d.said=BAD_PIN;return}
        if(d.mode=="nearby" && d.point==null) {d.said=NO_POINT;return}
        if(shape!=null && !shape.optBoolean("ok")) {d.refuseName(nameWord(shape.str("why")));return}
        val data=obj("any" to true,"name" to (shape?.str("text",d.name) ?: JSONObject.NULL),"mode" to d.mode,
            "scene" to g.sceneFor(KubbMode.KUBB),"pin" to pin.ifEmpty {null},"point" to d.point.takeIf {d.mode=="nearby"})
        g.beforeHosting {
            d.busy=true
            g.runTask(false) {
                try {
                    val p=g.api.send("pitches","POST",data).getJSONObject("pitch")
                    // left while it was being made: the pitch is in Yours
                    if(g.page!=Page.MAKE || g.draft!==d)return@runTask
                    g.goTo(p,g.gamesHere(),pin,d.invite)
                } catch(e:CancellationException) {throw e}
                catch(e:Refusal) {
                    val why=e.payload.str("why")
                    if(e.message=="bad-name" && why.isNotEmpty()) {
                        d.refuseName(nameWord(why))
                        d.offers=(e.payload.optJSONArray("suggestions") ?: JSONArray()).strings().filter(String::isNotEmpty).take(3)
                    } else d.said=makeWords[e.message] ?: NOT_MADE
                } catch(_:Exception) {d.said=UNREACHED}
                finally {d.busy=false}
            }
        }
    }
    val scroll=rememberScrollState()
    // what it has to say stands last, often under the fold
    LaunchedEffect(d.said) {if(d.said.isNotEmpty()) {withFrameNanos { };scroll.animateScrollTo(scroll.maxValue)}}
    // and a refused name is said under the name, which may be past the top
    val nameSays=remember {BringIntoViewRequester()}
    LaunchedEffect(d.refusals) {if(d.refused.isNotEmpty()) {withFrameNanos { };nameSays.bringIntoView()}}
    Column(Modifier.weight(1f,false).verticalScroll(scroll).padding(20.dp,16.dp,20.dp,16.dp)) {
        CardTitle(tx("New pitch"))
        Note(tx("You can't change who can join or the PIN later."))
        if(typed)Step(null) {
            Row(verticalAlignment=Alignment.CenterVertically) {Label(tx("Name"));Copy(" "+tx("(optional)"),size=14)}
            Column(Modifier.bringIntoViewRequester(nameSays),Arrangement.spacedBy(8.dp)) {
                InkField(d.name,tx("Name"),placeholder=tx("Like Lakeside Lawn"),words=true,done={make()}) {d.name=it.take(NAME_MAX);d.refused="";d.offers=emptyList()}
                Note(tx(when {
                    d.refused.isNotEmpty() -> d.refused
                    shape==null -> "If you leave this empty, the pitch uses its tag."
                    shape.optBoolean("ok") -> "Looks good."
                    else -> nameWord(shape.str("why"))
                }),Modifier.semantics {liveRegion=LiveRegionMode.Polite})
                NameOffers(d.offers) {d.name=it;d.refused="";d.offers=emptyList()}
            }
        }
        Step(tx("Who can find it")) {
            Segments(listOf("invite","open","nearby"),d.mode,Modifier.fillMaxWidth()) {d.mode=it;d.said=""}
            Note(tx(when(d.mode) {
                "open" -> "Listed for everyone. Anyone can find it and join."
                "nearby" -> "Open, and listed near its place. Anyone close by can find it and join."
                else -> "Only people with the link can join."
            }))
            if(d.mode=="nearby")Place(g,d)
        }
        Step(null) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Label(tx("PIN to get in"),Modifier.weight(1f))
                Segments(listOf("off","on"),if(d.locked)"on" else "off",Modifier.width(144.dp)) {d.locked=it=="on";d.said=""}
            }
            if(d.locked)CodeBoxes(d.pin,tx("PIN to get in"),Modifier.typedFirst(g).widthIn(max=248.dp),4,{make()}) {d.pin=it;d.said=""}
            Note(tx("Needed to play or watch."))
        }
        Said(tx(d.said))
    }
    Box(Modifier.fillMaxWidth().height(2.dp).padding(horizontal=3.dp).background(LocalSkin.current.header))
    Row(Modifier.fillMaxWidth().padding(20.dp,12.dp),Arrangement.SpaceBetween,Alignment.CenterVertically) {
        Quiet(tx("CANCEL"),"make-cancel",Modifier.padding(horizontal=10.dp)) {g.back()}
        FootButton(tx(if(d.busy)"MAKING…" else "MAKE"),"make-pitch",enabled=!d.busy) {make()}
    }
}
/** A guest's card: hosting takes an account, playing on the pitch does not. */
@Composable private fun ColumnScope.SignInToMake(g:Game) {
    val tx=LocalPhrases.current
    Column(Modifier.weight(1f,false).verticalScroll(rememberScrollState()).padding(20.dp,16.dp)) {
        CardTitle(tx("New pitch"))
        Note(tx("Sign in to make a pitch. Your friends can play on it without an account."))
    }
    Box(Modifier.fillMaxWidth().height(2.dp).padding(horizontal=3.dp).background(LocalSkin.current.header))
    Row(Modifier.fillMaxWidth().padding(20.dp,12.dp),Arrangement.SpaceBetween,Alignment.CenterVertically) {
        Quiet(tx("CANCEL"),"make-cancel",Modifier.padding(horizontal=10.dp)) {g.back()}
        if(g.accounts && g.enabled("accounts"))FootButton(tx("SIGN IN"),"make-sign-in") {g.push(Page.ACCOUNT)}
    }
}
/** One of the card's steps, under a line. */
@Composable private fun Step(name:String?,content:@Composable ColumnScope.()->Unit) {
    Column(Modifier.fillMaxWidth().padding(top=14.dp)) {
        Box(Modifier.fillMaxWidth().height(2.dp).background(LocalSkin.current.header))
        Column(Modifier.fillMaxWidth().padding(top=14.dp),Arrangement.spacedBy(8.dp)) {
            if(name!=null)Label(name,Modifier.semantics {heading()})
            content()
        }
    }
}
/** Where a nearby pitch is: this device's place, where it has one to give, or a town. */
@Composable private fun Place(g:Game,d:PitchDraft) {
    val tx=LocalPhrases.current
    var said by remember {mutableStateOf("")}
    if(LOCATES) {
        Label(tx("Where"),Modifier.padding(top=6.dp))
        Nearby(g,{said=it}) {d.point=it;d.town=null;d.said="";said="Your location, to about 1 km"}
        Said(tx(said),0.dp)
    }
    CityPart(g,d.town,{Label(tx("Or pick a town"))},6.dp) {town->
        d.town=town;d.said="";said=""
        d.point=town?.let {obj("lat" to it.num("lat"),"lon" to it.num("lon"))}
    }
    Note(tx("Its spot is kept to about 1 km. Others see only how far away it is."))
}

/** The nine scenes, three by three, the picked one ringed, and its line under them ("Park · Everyday. Forgiving and relaxed..."). */
@Composable internal fun SceneTiles(g:Game,picked:String,select:(String)->Unit) {
    val tx=LocalPhrases.current
    val gold=Gold
    val skin=LocalSkin.current
    Column(Modifier.fillMaxWidth().selectableGroup(),Arrangement.spacedBy(8.dp)) {
        for(row in g.scenes.chunked(3))Row(Modifier.height(IntrinsicSize.Min),Arrangement.spacedBy(8.dp)) {
            for(scene in row) {
                val id=scene.str("id")
                val on=id==picked
                Column(Modifier.weight(1f).fillMaxHeight().drawBehind {
                    if(on) {
                        val out=2.5.dp.toPx()
                        drawRoundRect(gold,Offset(-out,-out),Size(size.width+2*out,size.height+2*out),CornerRadius(8.dp.toPx()),Stroke(3.dp.toPx()))
                    }
                }.semantics {selected=on;role=Role.RadioButton}.press(id="scene-$id") {select(id)}.outline(if(on)Ink else skin.field,6),horizontalAlignment=Alignment.CenterHorizontally) {
                    SceneArt(id,Modifier.fillMaxWidth().aspectRatio(96f/56))
                    Box(Modifier.fillMaxWidth().height(3.dp).background(Ink))
                    Box(Modifier.weight(1f).heightIn(min=28.dp).padding(1.dp,5.dp),Alignment.Center) {
                        Text(tx(scene.str("name")),fontFamily=Body,fontWeight=FontWeight.Bold,fontSize=14.sp,lineHeight=17.sp,textAlign=TextAlign.Center,
                            color=if(on)Paper else Ink)
                    }
                }
            }
            repeat(3-row.size) {Spacer(Modifier.weight(1f))}
        }
    }
    val group=g.scenes.firstOrNull {it.str("id")==picked}?.str("group").orEmpty().title()
    Copy(g.sceneName(picked)+" · "+tx(group)+". "+tx(sceneFeel(picked)),Modifier.heightIn(min=40.dp).semantics {liveRegion=LiveRegionMode.Polite},size=15)
}
