package com.throwingwood.app

import android.content.Intent
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.throwingwood.input.Source
import com.throwingwood.renderer.TimedThrow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ControllerTest {
    @Test fun practiceUsesOriginalEventTimesAndBackCancels() {
        val i=InstrumentationRegistry.getInstrumentation()
        val intent=Intent(i.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity=i.startActivitySync(intent) as MainActivity
        lateinit var g:Game
        i.runOnMainSync { g=ViewModelProvider.create(activity)[GameModel::class.java].game }
        repeat(100) { if(!g.loaded)SystemClock.sleep(50) }
        i.runOnMainSync {
            check(g.local && g.loaded)
            g.practice()
        }
        i.waitForIdleSync()
        fun key(code:Int,time:Long) {
            for(action in 0..1)activity.dispatchKeyEvent(KeyEvent(time,time,action,code,0,0,-1,0,0,InputDevice.SOURCE_GAMEPAD))
        }
        i.runOnMainSync {
            val now=SystemClock.uptimeMillis()
            assertEquals(Page.BOARD,g.page)
            val timing=g.session.state.getJSONObject("dial").getJSONObject("timing")
            val down=kotlin.math.ceil(1000*timing.getDouble("back")/timing.getDouble("descent")).toLong()
            key(KeyEvent.KEYCODE_BUTTON_A,now-down)
            key(KeyEvent.KEYCODE_BUTTON_R2,now)
            assertEquals(Source.XBOX,g.controls.source)
            assertEquals(TimedThrow.Phase.RELEASE,g.session.stroke.phase)
            assertEquals(timing.getDouble("back"),g.session.stroke.hand.back,.1)
            key(KeyEvent.KEYCODE_BUTTON_START,now)
            assertEquals(Page.MENU,g.page)
            assertEquals(TimedThrow.Phase.THROW,g.session.stroke.phase)
        }
        // by way of the system, as a controller's comes: that is what gives the screen its focus. The menu is
        // there to choose from once it has been drawn
        var chosen=false
        repeat(100) {
            if(chosen)return@repeat
            val now=SystemClock.uptimeMillis()
            for(action in 0..1)i.uiAutomation.injectInputEvent(KeyEvent(now,now,action,KeyEvent.KEYCODE_DPAD_DOWN,0,0,-1,0,0,InputDevice.SOURCE_GAMEPAD),true)
            SystemClock.sleep(50)
            i.runOnMainSync { chosen=g.controls.select!=null }
        }
        assertTrue("the menu answers the controller",chosen)
        i.runOnMainSync {
            key(KeyEvent.KEYCODE_BUTTON_B,SystemClock.uptimeMillis())
            assertEquals(Page.BOARD,g.page)
            activity.finish()
        }
    }
}
