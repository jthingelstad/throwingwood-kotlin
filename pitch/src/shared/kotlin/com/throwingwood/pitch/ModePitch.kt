package com.throwingwood.pitch

import com.throwingwood.engine.*
import org.json.JSONArray
import org.json.JSONObject

/** Wire identifiers are independent of the localized screen captions. */
enum class KubbMode(val id:String,val title:String,val scene:String,val revision:Int,val game:String?=null) {
    KUBB("kubb","Kubb","day",0),
    BASEBALL("baseball","Baseball Kubb","ballpark",4),
    POWER("power","Power Kubb","forge",2),
    SPEED("speed","King Race","speedway",2,"kingrace"),
    MANY("speed","Kubb 99","speedway",2,"many");

    val race get()=game!=null
    /** The `game` a pitch, a link or a move names: none for a mode's first. */
    val named get()=game.takeIf {this==MANY}
    val variant get()=id.takeUnless {this==KUBB}
    val label get()=if(this==POWER)"Power Kubb" else title

    /** The match's own state is of this game, on rules this app plays. */
    fun validNeed(state:JSONObject)=state.str("id")==id && state.optInt("rev")==revision && (!race || state.str("game")==game)
    companion object {
        val LEVELS=listOf("beginner","club","pro")
        /** The game of a pitch's document or record: null for one this app does not know. */
        fun of(doc:JSONObject)=of(doc.str("variant","kubb"),doc.str("game"))
        fun of(variant:String,game:String=""):KubbMode?=when {
            variant=="speed" && game=="many" -> MANY
            variant=="speed" && game in listOf("","kingrace") -> SPEED
            game.isNotEmpty() -> null
            else -> entries.firstOrNull {it.id==variant}
        }
    }
}

/** What Send Feedback posts to `report`. A game mode's match names the mode, and which of
 *  its games where it has several; Kubb's names neither (API.md "report"). [language] is the one
 *  the words were in: a wrong translation is looked up by it. */
fun feedback(text:String,where:String,mode:KubbMode,engine:String,client:String,language:String)=obj("r" to
    obj("kind" to "feedback","mode" to where,"text" to text.trim(),"engine" to engine,"client" to client,"language" to language).apply {
        mode.variant?.let {put("variant",it)}
        mode.game?.let {put("game",it)}
    })

/** What this player brings to a pitch: the [account] they are signed in to (blank for a guest), the game the pitch
 *  was opened for, and their own options for its first match, when they are who made it. */
data class ModePitch(val account:String,val mode:KubbMode,val innings:Int=6,val level:String="") {
    init { require(innings in 6..9) }
    /** Their options for a new pitch's first match of [mode], or null for the game's own. */
    fun options(mode:KubbMode)=when {
        mode==KubbMode.BASEBALL && innings!=6 -> options(innings)
        mode==KubbMode.MANY && level in KubbMode.LEVELS.drop(1) -> computers(level)
        else -> null
    }
    companion object {
        /** The most people on a side, in every game: twelve on a pitch. */
        const val SEATS=6
        /** The pitch server could not read who joins. Joining again asks for a new card. */
        const val NO_CARD="We couldn't see who you are"
        const val UPDATE="This pitch needs a compatible version of the game."
        /** The mode is paused for everybody (`disabled` in `GET /modes`). */
        const val PAUSED="This mode is currently unavailable."
        private const val START_OPTIONS="Update the app to get the newest version, then start: this game has an option yours does not know."
        /** Why the pitch server started nothing, by its code (PROTOCOL.md 4e). As on the web, a racer
         *  who had just gone (`away`) needs no words: the lobby shows who is there. Null for any other code. */
        fun startRefused(code:String)=when(code) {
            "options" -> START_OPTIONS
            "variant" -> PAUSED
            "away" -> ""
            else -> null
        }
        const val NOT_STARTED="The match couldn't start. Try again."
        const val PIN="Check the four-digit PIN and join again."
        fun seats(doc:JSONObject,side:String)=doc.child("teams").optJSONArray(side)?.optString(0).orEmpty()
        fun options(innings:Int)=obj("options" to obj("variantOptions" to obj("innings" to innings)))
        fun computers(level:String)=obj("options" to obj("variantOptions" to obj("level" to level)))
        /** The people with a place in a race's lobby, in the order they take their lanes: A1, B1, A2, B2, ... */
        fun racers(doc:JSONObject):List<String> {
            val (a,b)=listOf("A","B").map {side->doc.child("teams").optJSONArray(side)?.let {l->List(l.length()) {l.optString(it)}}.orEmpty()}
            return (0 until maxOf(a.size,b.size)).flatMap {listOfNotNull(a.getOrNull(it),b.getOrNull(it))}
        }
        /** What a match's players are kept by: its two sides, or in a race the lanes A to L. */
        fun sidesIn(players:JSONObject)=listOf("A","B")+('C'..'L').map(Char::toString).filter(players::has)
    }
}
