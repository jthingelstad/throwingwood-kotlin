package com.throwingwood.pitch

import com.throwingwood.engine.*
import kotlinx.coroutines.sync.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * What Home shows, in one call (API.md "Home in one call"; the web's src/net/home.ts): `account/home`
 * answers what a screen would else ask one part at a time, and once for each mode. A part the api
 * could not read, or one from an api with no such call, is asked for by itself.
 */
class HomeAnswers(private val owner:()->String,private val now:()->Long={System.nanoTime()/1_000_000},
                  private val ask:suspend (String)->JSONObject) {
    private val turn=Mutex()
    private val writes=AtomicInteger()
    private val kept=HashMap<String,JSONObject>()
    private var whose=""
    private var at:Long?=null
    private var stamp=0
    private var modes:Pair<Long,JSONObject>?=null
    /** This api answers no `account/home`. */
    private var missing=false

    /** Something was written, or paid: what is kept may be from before it. */
    fun forget() {writes.incrementAndGet()}
    /** The languages just saved, put in the kept account: nothing else Home shows changed, so it is not asked again. */
    suspend fun language(saved:JSONObject)=turn.withLock {
        val account=kept[ACCOUNT]?.optJSONObject("account")?.takeIf {it.optString("id")==saved.optString("id")} ?: return@withLock
        for(key in listOf("language","deviceLanguage"))account.put(key,saved.opt(key) ?: JSONObject.NULL)
    }
    /** What `GET` [path] answers, from Home's answer while that is fresh. */
    suspend fun read(path:String):JSONObject {
        if(path !in PARTS)return ask(path)
        return turn.withLock {
            if(owner().isEmpty() || missing) {
                if(path!=MODES)null
                else modes?.takeIf {now()-it.first<MODES_MS}?.second ?: ask(MODES).also {modes=now() to it}
            } else {
                try {load()} catch(_:Refusal) { /* its own call says what is wrong */ }
                kept[path]
            }?.let {JSONObject(it.toString())}
        } ?: ask(path)
    }
    /** The player's own pitch, made the first time Home is asked for; null for one with no player card. */
    suspend fun backyard():JSONObject?=turn.withLock {
        load()
        kept[BACKYARD]?.let {JSONObject(it.toString())}
    }
    private fun fresh()=at?.let {now()-it<FRESH_MS}==true && whose==owner() && stamp==writes.get()
    private suspend fun load() {
        if(missing || fresh())return
        kept.clear();at=null
        // an answer a write overtook may be from before it: asked once more, and one overtaken again is not kept
        repeat(2) {
            val before=writes.get()
            val answer=try {ask(HOME)} catch(e:Refusal) {
                if(e.status==404)missing=true
                throw e
            }
            answer.optJSONObject("modes")?.let {modes=now() to it}
            if(before!=writes.get())return@repeat
            if(answer.optJSONObject("account")==null)return
            keep(answer)
            whose=owner();at=now();stamp=before
            return
        }
    }
    private fun keep(answer:JSONObject) {
        kept[ACCOUNT]=obj("account" to answer.child("account")).also {if(answer.has("here"))it.put("here",answer.get("here"))}
        fun part(path:String,key:String) {answer.optJSONObject(key)?.let {kept[path]=it}}
        part(MODES,"modes");part(BACKYARD,"backyard");part(CHIPS,"chips");part(BADGES,"badges");part(ALL_BADGES,"modeBadges")
        // the gifts not seen come with the chips
        answer.optJSONObject("chips")?.takeIf {it.opt("news") is JSONArray}?.let {kept[NEWS]=it}
        answer.optJSONArray("pitches")?.let {kept[PITCHES]=obj("pitches" to it)}
        val games=answer.child("games")
        for(id in VARIANTS)games.optJSONObject(id)?.let {kept[games(id)]=it}
    }
    companion object {
        const val FRESH_MS=20_000L
        const val MODES_MS=300_000L
        const val HOME="account/home"
        const val ACCOUNT="account"
        const val MODES="modes"
        const val CHIPS="account/chips?variant=any"
        const val BADGES="account/badges"
        const val ALL_BADGES="account/badges?variant=any"
        const val PITCHES="account/pitches?variant=any"
        const val NEWS="account/news"
        private const val BACKYARD="account/backyard"
        val VARIANTS=listOf("kubb")+KubbMode.entries.mapNotNull {it.variant}.distinct()
        /** The first page of a mode's games. */
        fun games(variant:String)="account/games"+if(variant=="kubb")"" else "?variant=$variant"
        private val PARTS=setOf(ACCOUNT,MODES,CHIPS,BADGES,ALL_BADGES,PITCHES,NEWS)+VARIANTS.map(::games)
        /** What is sent and changes nothing Home shows. */
        fun quiet(path:String)=path=="account/card-token" || path=="account/language" || path=="account/games/match" || path=="account/chips/match"
    }
}
