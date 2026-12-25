package com.neostream.app.ui
import com.neostream.app.model.PlaybackTelemetry
import org.junit.Test
import org.junit.Assert.*

class PlaybackPressureTest {
    private val p = PlaybackPressure()
    private val t = PlaybackTelemetry(url="test", paused=false, readyState=4,videoHeight=720)
    private fun step(time: Long, total: Long, lost: Long, source: PlaybackTelemetry=t) {
        p.sample(time,source.copy(totalFrames=total,droppedFrames=lost),true)
    }
    @Test fun preserveCadence() {
        step(0,0,0)
        step(1500,36,9)
        assertTrue(p.easing)
        for (fps in listOf(24,25,30,50,60)) {
            assertEquals(fps,p.target(fps,false,false))
            assertEquals(20,p.target(fps,false,true))
            assertEquals(20,p.target(fps,true,false))
        }
    }
    @Test fun sustainedPressureOnly() {
        step(0,0,0)
        step(1500,36,2)
        assertFalse(p.easing)
        step(3000,72,4)
        assertTrue(p.easing)
        step(12000,288,20)
        assertFalse(p.easing)
        step(14000,336,40)
        assertFalse(p.easing)
        step(34000,816,120)
        assertTrue(p.easing)
    }
    @Test fun majorBurstAndReset() {
        step(0,0,0)
        step(2000,48,9)
        assertTrue(p.easing)
        step(3000,72,11,t.copy(paused=true))
        assertFalse(p.easing)
        step(4000,10,0)
        assertFalse(p.easing)
    }
    @Test fun ignoreLowResolutionOrDisabled() {
        step(0,0,0)
        step(1500,36,18,t.copy(videoHeight=540))
        assertFalse(p.easing)
        p.sample(3000,t.copy(totalFrames=90,droppedFrames=30),false)
        assertFalse(p.easing)
    }
}
