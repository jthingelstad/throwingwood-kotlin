package com.throwingwood.desktop

import com.throwingwood.app.Game
import com.throwingwood.app.Page
import com.throwingwood.app.strings
import com.throwingwood.engine.*
import com.throwingwood.input.*
import com.throwingwood.pitch.Endpoints
import com.throwingwood.pitch.EngineWords
import com.throwingwood.renderer.*
import kotlinx.coroutines.*
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import kotlin.test.*

/**
 * Two engines in one build (docs/ENGINES.md), with real engines (`twoEngines`): the build's
 * own two, or while it carries one its newest and a relabelled copy one minor below, or with
 * TW_NEWER_ENGINE an untagged kubb-engine as the newest. A kept solo match reopens on its
 * own engine, one this build does not carry is refused, and a pitch plays on the newest
 * engine its host and players share, each client on that engine's own Lua state.
 */
class TwoEnginesTest {
    private val dir=Files.createTempDirectory("two-engines").toFile()
    @AfterTest fun clean() { dir.deleteRecursively() }
    private fun two(name:String)=twoEngines(File(dir,"engines-$name"))

    @Test fun aKeptSoloMatchOnTheOlderEngineReopensOnIt() {
        val games=File(dir,"player")
        val catalog=two("solo")
        val (newest,old)=catalog.carries
        Game(games,carried=catalog).use { g ->
            g.useEngine(g.engines.engine(old))
            g.session.open(Session.Mode.BACKYARD,Backyard(togo=false).options("Mighty Maple",1001))
            assertEquals(old,EngineCatalog.majorMinor(g.session.track.str("engine")))
            assertTrue(g.saveExists)
        }
        Game(games,carried=two("solo-again")).use { g ->
            assertNull(g.engines.loaded(old),"an older engine is made only when a match needs it")
            g.play(resume=true)
            assertEquals("",g.error)
            assertEquals(Page.BOARD,g.page)
            assertEquals(old,g.session.engine.minor)
            assertEquals(g.session.track.str("hash"),g.session.engine.call("hash").str("hash"))
            assertNotSame(g.engine,g.session.engine)
            g.practice()
            assertEquals(newest,g.session.engine.minor)
        }
        // a build without that engine says it is an old match
        val alone=two("alone").let { it.alone(it.newest) }
        Game(games,carried=alone).use { g ->
            g.play(resume=true)
            assertEquals(EngineWords.OLD_SAVE,g.error)
            assertEquals(Page.PLAY,g.page)
            // told once: it is dropped, and PLAY starts a new match
            assertFalse(g.saveExists)
            assertEquals(listOf(newest),g.engines.carries)
            g.error=""
            g.play()
            assertEquals("",g.error)
            assertEquals(Page.BOARD,g.page)
            assertEquals(newest,g.session.engine.minor)
        }
    }
}
