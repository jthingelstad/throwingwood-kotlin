package com.throwingwood.app

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import com.throwingwood.engine.*
import com.throwingwood.pitch.*

/** A mode of several games asks which (the web's gamesCard with no levels: there is no computer to pick one for). */
internal fun Game.pickGame(open:List<KubbMode>,pick:(KubbMode)->Unit)=show(phrases("Pick a game")) {
    val tx=LocalPhrases.current
    Text(HomeMode.of(open.first()).title.uppercase(),fontFamily=Body,fontWeight=FontWeight.ExtraBold,fontSize=14.sp,letterSpacing=1.12.sp,color=Muted)
    Heading(tx("Pick a game"),28,Modifier.semantics {heading()})
    open.forEachIndexed {i,which->
        Column(Modifier.fillMaxWidth().border(2.dp,Ink.copy(alpha=.2f),RoundedCornerShape(12.dp)).padding(10.dp),Arrangement.spacedBy(6.dp)) {
            Act(title(which),"friend-${which.name.lowercase()}",color=if(i==0)Gold else Paper,enabled=!busy) {over=null;pick(which)}
            Copy(tx(which.line))
        }
    }
}
/** Speed Kubb's two games, each in a line. */
internal val KubbMode.line get()=if(this==KubbMode.MANY)"Last one standing" else "First to clear five and the king"
