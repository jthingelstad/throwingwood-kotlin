package com.throwingwood.app

import androidx.test.platform.app.InstrumentationRegistry
import com.throwingwood.engine.*
import com.throwingwood.pitch.*
import com.throwingwood.renderer.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class OnlineTest {
    @Test fun directoryActions() {
        assertEquals("JOIN",directoryAction(obj("house" to true, "free" to org.json.JSONObject.NULL)))
        assertEquals("JOIN",directoryAction(obj("players" to 1, "free" to 1)))
        assertEquals("WATCH",directoryAction(obj("state" to "playing", "free" to 0)))
        assertEquals("OPEN",directoryAction(obj("pin" to true, "players" to 1, "free" to 1)))
        assertEquals("OPEN",directoryAction(obj("players" to 0)))
        assertEquals("OPEN",directoryAction(obj("house" to true, "free" to 0, "state" to "idle")))
    }

    @Test fun twoPlayersThrowForFirstAndReconnect() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("loopback")=="yes")
        runBlocking(Dispatchers.Main) {
            val assets=InstrumentationRegistry.getInstrumentation().targetContext.assets
            val scope=this
            fun api()=Transport(Endpoints.debug,object:Credentials {
                val store=mutableMapOf<String,String?>()
                override fun read(key:String)=store[key]
                override fun put(key:String,value:String?){store[key]=value}
            },BuildConfig.VERSION_NAME)
            val owner=api()
            val guest=api()
            val code=owner.send("pitches","POST",obj("quick" to true,"any" to true,"name" to org.json.JSONObject.NULL)).child("pitch").str("code")
            class Player(source:Transport,host:Boolean) {
                val e=Engine(assets)
                val s=Session(e)
                var loaded=0
                val r=Pitch(source,e,scope,code,false,if(host)"Giddy Ginkgo" else "Brisk Juniper","standard","",host)
                init {
                    r.installed={s.open(Session.Mode.ONLINE);loaded++}
                    r.onMove={result,action->s.remote(result,action)}
                    r.controlChanged={if(!s.busy)s.refresh()}
                    r.available={!s.busy}
                    s.gate=r::permission
                    s.commit={a,after->r.act(a,after.str("hash"))}
                    s.togoClock={r.togo?.let {t->TogoCount.Clock(t.left?.let {it/1000.0},t.held)}}
                }
                var threw=false
                /** One frame of the count, on the device's own clock; the swing it starts is thrown. */
                fun step() {
                    val now=System.nanoTime()/1e9
                    if(threw || !s.togoCounts)return
                    s.togoStep(now)
                    if(s.stroke.phase!=TimedThrow.Phase.THROW) {threw=true;s.letFly(now)}
                }
                fun close(){r.leave();e.close()}
            }
            val one=Player(owner,true)
            val two=Player(guest,false)
            suspend fun until(step:String,condition:()->Boolean) {
                repeat(300) {
                    if(condition())return
                    for(p in listOf(one,two)) {if(p.loaded>0)p.step();if(p.s.busy)p.s.tick(.1)}
                    delay(20)
                }
                error(step+" "+listOf(one,two).joinToString {p->"${p.r.status} n=${p.r.n} seq=${p.r.seq} loaded=${p.loaded} kind=${p.s.kind} ready=${p.s.ready}"})
            }
            try {
                one.r.connect()
                until("host"){one.r.canWrite}
                two.r.connect()
                until("join"){two.r.canWrite && one.r.members.length()==2}
                for((p,side) in listOf(one to "A",two to "B")){
                    p.r.edit("joinTeam",obj("id" to p.r.you,"side" to side))
                    until("seats"){one.r.doc.child("teams").strings(side).isNotEmpty() && two.r.doc.child("teams").strings(side).isNotEmpty()}
                }
                one.r.edit("setOptions",obj("options" to obj("togo" to "on")))
                until("options"){one.r.canWrite}
                one.r.start(stamp())
                until("start"){one.loaded==1 && two.loaded==1}
                // 3, 2, 1, and both swing at once: neither baton is made until both are in
                assertTrue(one.s.togoCounts && two.s.togoCounts)
                until("both throw"){one.threw && two.threw}
                until("both in"){one.r.seq>=2 && two.r.seq>=2 && !one.s.busy && !two.s.busy}
                assertEquals(one.e.call("hash").str("hash"),two.e.call("hash").str("hash"))
                // A protocol $7 resume applies the missing actions and keeps
                // the installed engine. A full reload is also valid.
                val seat=two.r.you
                val seq=two.r.seq
                two.r.connect()
                assertFalse(two.r.live)
                until("reconnect"){two.r.live && two.r.seq==seq}
                assertEquals(seat,two.r.you)
                assertEquals("B",two.r.playingSide)
                assertEquals(one.e.call("hash").str("hash"),two.e.call("hash").str("hash"))
            } finally {one.close();two.close()}
        }
    }
}
