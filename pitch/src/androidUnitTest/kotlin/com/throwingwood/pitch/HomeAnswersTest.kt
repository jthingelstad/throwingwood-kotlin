package com.throwingwood.pitch

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Home in one call: what is kept, for how long, and when each thing is asked for on its own. */
class HomeAnswersTest {
    private var time=0L
    private var who="kim"
    private val asked=mutableListOf<String>()
    private var answer:()->JSONObject={home()}
    private val home=HomeAnswers({who},{time}) {path->
        asked+=path
        if(path==HomeAnswers.HOME)answer() else JSONObject().put("own",path)
    }
    private fun home()=JSONObject().put("account",JSONObject().put("id","a1")).put("here",true)
        .put("modes",JSONObject().put("modes",JSONArray()))
        .put("backyard",JSONObject().put("code","abcdefgh"))
        .put("chips",JSONObject().put("balance",120).put("news",JSONArray()))
        .put("badges",JSONObject().put("badges",JSONArray())).put("modeBadges",JSONObject().put("badges",JSONArray()))
        .put("pitches",JSONArray().put(JSONObject().put("code","abcdefgh")))
        .put("games",JSONObject().put("kubb",JSONObject().put("games",JSONArray())))
    private fun read(path:String)=runBlocking {home.read(path)}

    @Test fun everythingHomeShowsIsOneCall() {
        assertEquals("a1",read(HomeAnswers.ACCOUNT).getJSONObject("account").getString("id"))
        assertEquals(120,read(HomeAnswers.CHIPS).getInt("balance"))
        assertEquals(1,read(HomeAnswers.PITCHES).getJSONArray("pitches").length())
        for(p in listOf(HomeAnswers.MODES,HomeAnswers.BADGES,HomeAnswers.ALL_BADGES,HomeAnswers.NEWS,HomeAnswers.games("kubb")))read(p)
        assertEquals("abcdefgh",runBlocking {home.backyard()}!!.getString("code"))
        assertEquals(listOf(HomeAnswers.HOME),asked)
    }
    @Test fun itIsAskedAgainWhenOldOrAfterAWriteOrForSomebodyElse() {
        read(HomeAnswers.CHIPS);time+=HomeAnswers.FRESH_MS-1;read(HomeAnswers.CHIPS)
        assertEquals(1,asked.size)
        time+=1;read(HomeAnswers.CHIPS);assertEquals(2,asked.size)
        home.forget();read(HomeAnswers.CHIPS);assertEquals(3,asked.size)
        who="alex";read(HomeAnswers.CHIPS);assertEquals(4,asked.size)
    }
    @Test fun aSavedLanguageIsInTheKeptAccountAtOnce() {
        val account={read(HomeAnswers.ACCOUNT).getJSONObject("account")}
        answer={home().apply {getJSONObject("account").put("language","sv").put("name","Kim")}}
        assertEquals("sv",account().getString("language"))
        runBlocking {home.language(JSONObject().put("id","a1").put("language","de").put("deviceLanguage","en"))}
        assertEquals("de",account().getString("language"));assertEquals("Kim",account().getString("name"))
        runBlocking {home.language(JSONObject().put("id","a1").put("language",JSONObject.NULL))}
        assertEquals(true,account().isNull("language"))
        runBlocking {home.language(JSONObject().put("id","b2").put("language","da"))}
        assertEquals(true,account().isNull("language"))
        assertEquals(listOf(HomeAnswers.HOME),asked)
    }
    @Test fun aPartTheApiCouldNotReadIsAskedForByItself() {
        answer={home().put("chips",JSONObject.NULL)}
        assertEquals(HomeAnswers.CHIPS,read(HomeAnswers.CHIPS).getString("own"))
        assertEquals(listOf(HomeAnswers.HOME,HomeAnswers.CHIPS),asked)
    }
    @Test fun anApiWithoutItIsAskedOnceAndThenEachThingAlone() {
        answer={throw Refusal(404,JSONObject())}
        read(HomeAnswers.CHIPS);read(HomeAnswers.BADGES)
        assertEquals(listOf(HomeAnswers.HOME,HomeAnswers.CHIPS,HomeAnswers.BADGES),asked)
    }
    @Test fun anAnswerAWriteOvertookIsAskedForOnceMore() {
        var n=0
        answer={if(n++==0)home.forget();home().put("chips",JSONObject().put("balance",n))}
        assertEquals(2,read(HomeAnswers.CHIPS).getInt("balance"))
        assertEquals(2,asked.size)
        // overtaken twice: nothing of it is kept, and the thing itself is asked for
        asked.clear();home.forget();answer={home.forget();home()}
        assertEquals(HomeAnswers.CHIPS,read(HomeAnswers.CHIPS).getString("own"))
        assertEquals(listOf(HomeAnswers.HOME,HomeAnswers.HOME,HomeAnswers.CHIPS),asked)
    }
    @Test fun signedOutAsksForTheModesAloneAndKeepsThem() {
        who=""
        read(HomeAnswers.MODES);time+=HomeAnswers.MODES_MS-1;read(HomeAnswers.MODES)
        assertEquals(listOf(HomeAnswers.MODES),asked)
        time+=1;read(HomeAnswers.MODES);assertEquals(2,asked.size)
    }
    @Test fun nobodySignsInWithAnotherPlayersAnswer() {
        read(HomeAnswers.CHIPS);who="alex";answer={JSONObject().put("account",JSONObject.NULL)}
        assertEquals(HomeAnswers.CHIPS,read(HomeAnswers.CHIPS).getString("own"))
    }
}
