package com.throwingwood.desktop

import com.throwingwood.app.*
import com.throwingwood.engine.*
import com.throwingwood.pitch.*
import com.throwingwood.renderer.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.nio.file.*
import java.nio.file.attribute.*
import kotlin.test.*

/** Players with no account: they join on a link, play, and are the same guest when they come back. They never host. */
class GuestTest {
    @Test fun aGuestJoinsPlaysAndComesBackAsThemselves() {
        val p=PlayedPitch()
        try {
            runBlocking(Dispatchers.Main) {
                val host=p.player("a","Lucky Larch");host.openInvitation(p.code)
                p.until("host") {host.pitch?.canWrite==true}
                val guest=p.player("g","Kind Kapok",signedIn=false,newcomer=true);guest.openInvitation(p.code)
                p.until("here") {guest.pitch?.canWrite==true && p.members.size==2}
                // no lesson on the way to a pitch, not even for a new player
                assertFalse(guest.session.lesson)
                if(guest.welcomed)guest.enter()
                assertTrue(host.pitch!!.mine && !guest.pitch!!.mine)
                val hello=p.frames("join").last()
                assertFalse(hello.has("card"))
                assertFalse(hello.has("key") && hello.str("key").isNotEmpty())
                for((side,g) in listOf("A" to host,"B" to guest)) {
                    p.until("may take $side") {g.pitch!!.canWrite}
                    g.pitch!!.edit("joinTeam",obj("id" to g.pitch!!.you,"side" to side))
                    p.until("took $side") {g.pitch!!.you in p.doc.child("teams").strings(side) && host.pitch!!.canWrite && g.pitch!!.canWrite}
                }
                host.pitch!!.edit("setOptions",obj("options" to obj("togo" to "off")))
                p.until("no throw to go") {host.pitch!!.canWrite && p.doc.child("settings").str("togo")=="off"}
                host.pitch!!.start(stamp())
                val games=listOf(host,guest)
                p.until("start") {games.all {it.page==Page.BOARD && it.pitch!!.canWrite}}
                // one at a time from here on, each throw checked by the pitch
                var clock=10.0
                repeat(3) {
                    p.until("one may throw") {games.count {it.session.ready}==1}
                    val g=games.single {it.session.ready};val seq=p.seq
                    val dial=g.session.state.child("dial")
                    val back=(dial.num("powerHi")+dial.num("powerLo"))/2;val stop=(dial.num("releaseHi")+dial.num("releaseLo"))/2
                    val t=dial.optJSONObject("timing") ?: JSONObject()
                    val power=clock+back/t.num("descent",90.0)
                    g.pressed(clock);g.pressed(power);g.pressed(power+(back+stop)/t.num("sweep",400.0))
                    clock+=10.0
                    p.until("thrown") {p.seq>seq && games.all {it.pitch!!.seq==p.seq && !it.session.busy}}
                    assertEquals(setOf(p.hash),games.map {it.session.engine.call("hash").str("hash")}.toSet())
                }
                // home and back: the same guest, with the key the pitch gave them, on the same side
                val you=guest.pitch!!.you;val side=guest.pitch!!.playingSide
                guest.home()
                p.until("away") {p.members[you]?.ws==null}
                guest.openInvitation(p.code)
                p.until("back") {guest.page==Page.BOARD && guest.pitch!!.playingSide==side}
                val back=p.frames("join").last()
                assertEquals(you,back.str("member"))
                assertEquals(p.members.getValue(you).key,back.str("key"))
                assertEquals(2,p.members.size)
                for(file in p.folder("g").resolve("guests").listFiles()!!)assertOwnerOnly(file.toPath())
            }
        } finally {runBlocking(Dispatchers.Main) {p.close()}}
    }
}

/** 0600 where the file system is POSIX; on Windows an ACL that names only the owner. */
private fun assertOwnerOnly(path: Path) {
    if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
        assertEquals("rw-------",PosixFilePermissions.toString(Files.getPosixFilePermissions(path)))
    } else {
        val view=Files.getFileAttributeView(path,AclFileAttributeView::class.java)
        assertEquals(listOf(view.owner),view.acl.map { it.principal() }.distinct())
    }
}
