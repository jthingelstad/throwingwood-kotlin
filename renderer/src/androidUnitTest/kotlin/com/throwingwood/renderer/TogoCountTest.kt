package com.throwingwood.renderer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The count to go on one device (the web's togo-count.ts). */
class TogoCountTest {
    private fun TogoCount.at(now:Double,busy:Boolean=false,letDown:Double?=null)=step("1:A",3000,null,true,busy,letDown,now)
    private fun TogoCount.go(from:Double):Double {
        var t=from
        while(t<from+10) {if(at(t) is TogoCount.Step.Start)return t;t+=.1}
        error("never started")
    }

    /** The menu opened on a swing the count started: counted again, never a miss. */
    @Test fun aMenuOnTheSwing() {
        val c=TogoCount()
        val first=c.go(10.0)
        c.started(first)
        assertNull(c.at(first+.1,busy=true))
        assertNull(c.at(first+5))
        assertNull(c.shown)
        assertEquals(4.5,c.go(first+5.1)-(first+5.1),.2)
    }

    @Test fun aSwingLetDownIsAMiss() {
        val c=TogoCount()
        val first=c.go(10.0)
        c.started(first)
        assertNull(c.at(first+.1,busy=true))
        assertTrue(c.at(first+2,letDown=first+1.9) is TogoCount.Step.Miss)
    }
}
