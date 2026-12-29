package com.throwingwood.renderer

import kotlin.math.ceil
import kotlin.math.min

/**
 * The throw to go both sides throw at once: 3, 2, 1, and the swing starts by itself (the web's
 * src/game/togo-count.ts). Times are the board's own seconds. Online the pitch says when GO is; with no
 * pitch this board counts for itself, from the moment its player may throw.
 */
class TogoCount {
    /** The pitch's count: the seconds left to GO, null while somebody is awaited, and the sides whose baton is in. */
    class Clock(val left:Double?,val held:List<String>)
    sealed interface Step {
        /** The swing begins, as of [at]. */
        class Start(val at:Double):Step
        /** The swing was let go by. */
        object Miss:Step
    }
    /** 3, 2, 1, then 0 for GO, or null. */
    var shown:Int?=null
        private set
    private var key=""
    private var at:Double?=null
    private var begun:Double?=null
    private var ticked:Double?=null

    fun reset() {shown=null;key="";at=null;begun=null;ticked=null}
    fun started(now:Double) {begun=now}
    /** [count]: ms. [mine]: this device throws in it. [busy]: the hand swings. [letDown]: when it was last let down.
     *  [held]: something is over the pitch (the menu), so no swing starts. */
    fun step(key:String,count:Int,clock:Clock?,mine:Boolean,busy:Boolean,letDown:Double?,now:Double,held:Boolean=false):Step? {
        if(key!=this.key) {this.key=key;at=null;begun=null}
        // the board stood still (a menu, another app): its own count begins again, a swing cut off too
        val away=ticked?.let {now-it>GAP} ?: false
        ticked=now
        if(clock!=null)at=clock.left?.let {now+it}
        else if(!busy && (away || held) && !wentBy(letDown)) {at=null;begun=null}
        else if(!busy && !mine)at=null
        else if(mine && at==null)at=now+LEAD+count/1000.0
        val go=at
        val t=go?.let {now-it}
        shown=number(t,count)
        if(!mine || busy || go==null || t==null || t<0)return null
        return if(t>LATEST || wentBy(letDown))Step.Miss else if(held)null else Step.Start(if(t<.2)go else now)
    }
    /** The swing started here was let down. */
    private fun wentBy(letDown:Double?)=begun?.let {letDown!=null && letDown>=it} ?: false
    companion object {
        private const val LEAD=1.5
        private const val GO=.7
        private const val LATEST=2.5
        private const val GAP=.5
        /** The number [t] seconds from GO. */
        fun number(t:Double?,count:Int=3000):Int? {
            val span=count/1000.0
            return if(t==null || t < -span || t>=GO)null else if(t>=0)0 else min(3,ceil(-t/span*3).toInt())
        }
    }
}
