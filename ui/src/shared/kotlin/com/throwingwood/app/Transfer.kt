package com.throwingwood.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.throwingwood.engine.*
import com.throwingwood.pitch.*
import com.throwingwood.renderer.Session

internal const val OTHERS_LEFT="The others went to play something else"
internal const val FAILED="That didn't work. Try again."

/** What else the host may pick for everybody here: a pitch takes any game, and nobody leaves it. */
fun GameCore.transferChoices(room:Pitch):List<KubbMode> {
    if(localGames==null || room!==pitch || onlineRefusal()!=null || !room.mine || !room.canWrite ||
        room.elsewhere || room.oldMatch || !room.doc.isNull("house"))return emptyList()
    if(room.n>0 && !(session.mode==Session.Mode.ONLINE && session.kind=="over"))return emptyList()
    return KubbMode.entries.filter {it!=room.mode && modeAccess(it)}
}
/** The scene this player's Kubb is played in: a mode has its own, and Kubb gets theirs back. */
internal fun GameCore.sceneFor(target:KubbMode)=if(target==KubbMode.KUBB)pitchOptions["scene"] ?: backyard.scene else null
/** The game [target] in this pitch's lobby, with everybody who can play it. */
internal fun GameCore.playNext(room:Pitch,target:KubbMode) {
    val win=session.winner.takeIf {room.n>0 && session.mode==Session.Mode.ONLINE}
    if(target !in transferChoices(room) || !room.playNext(target,scene=sceneFor(target),win=win))toast=FAILED
}

@NonSkippableComposable
@Composable internal fun TransferPicker(g:Game,r:Pitch) {
    g.revision
    val tx=LocalPhrases.current
    if(g.transferChoices(r).isEmpty())return
    Act(tx("Play something else"),"take-everyone",enabled=!g.busy){g.elseCard(r)}
}
/** Another game, for everybody here (the web's src/modes/other.js): the other modes, one tap each. Who cannot
 *  come along is named before anybody leaves. */
internal fun Game.elseCard(r:Pitch) {
    var picked by mutableStateOf<KubbMode?>(null)
    val choices=transferChoices(r)
    fun go(target:KubbMode) {over=null;if(pitch===r)playNext(r,target)}
    show(phrases("Play something else"),phrases("Play something else")) {
        revision
        val tx=LocalPhrases.current
        val names=if(picked==null)emptyList() else r.leftBehind()
        if(names.isEmpty())Copy(tx("Everyone here comes along."))
        if(pitch!==r)return@show
        for(target in choices)ModeRow(target,"take-${target.id}"+target.named?.let {"/$it"}.orEmpty(),true) {
            if(r.leftBehind().isEmpty())go(target) else picked=target
        }
        if(names.isNotEmpty()) {
            Strong(tx("Can't come along: {0}. They need the newest version.",names.joinToString(", ")),
                Modifier.semantics {liveRegion=LiveRegionMode.Polite},size=15)
            LobbyButton(tx("GO WITHOUT THEM"),"take-without") {picked?.let(::go)}
        }
    }
}
/** A mode to pick: its picture, its name and its line; each of Speed Kubb's two games has its own. */
@Composable private fun Game.ModeRow(target:KubbMode,id:String,enabled:Boolean,onTap:()->Unit) {
    val tx=LocalPhrases.current
    val mode=HomeMode.of(target)
    Row(Modifier.graphicsLayer {alpha=if(enabled)1f else .5f}.fillMaxWidth().heightIn(min=72.dp).press(enabled,id,onTap)
        .background(Ink.copy(alpha=.06f),RoundedCornerShape(12.dp)).padding(12.dp,6.dp),Arrangement.spacedBy(12.dp),Alignment.CenterVertically) {
        Art("modes/${mode.id}.webp",Modifier.size(64.dp,48.dp))
        Column(Modifier.weight(1f)) {
            Strong((if(target.race)tx.title(target) else mode.title)+if(beta(mode))" · "+tx("Preview") else "")
            Copy(tx(if(target.race)target.line else mode.line))
        }
    }
}
