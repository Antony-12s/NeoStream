package com.neostream.app.ui

import com.neostream.app.model.PlaybackTelemetry
import org.junit.Assert.*
import org.junit.Test
import com.neostream.app.ui.StartupBuffer.Action.*

class StartupBufferTest {
    private val t=PlaybackTelemetry(url="https://www.netflix.com/watch/1",playerActive=true,videoHeight=720,
        paused=false,readyState=4,durationSec=7000,bufferedSec=30,totalFrames=100,droppedFrames=20)
    private val s=StartupBuffer()
    @Test fun waitsOnlyAtStartup() {
        assertEquals(PAUSE,s.update(t,0,true))
        assertEquals(NONE,s.update(t.copy(paused=true),17000,true))
        assertEquals(RESUME,s.update(t.copy(paused=true),18000,true))
        assertEquals(NONE,s.update(t,20000,true))
    }
    @Test fun inactiveCancelsResume() {
        s.update(t,0,true)
        s.update(t.copy(paused=true),3000,false)
        assertEquals(NONE,s.update(t.copy(paused=true),22000,true))
    }
    @Test fun respectsUser() {
        assertEquals(NONE,s.update(t.copy(paused=true),0,true))
        s.update(t,1000,true)
        s.update(t.copy(paused=true),3000,true)
        s.cancel()
        assertEquals(NONE,s.update(t.copy(paused=true),30000,true))
    }
    @Test fun slowBufferBounded() {
        s.update(t,0,true)
        val low=t.copy(bufferedSec=1,paused=true)
        assertEquals(NONE,s.update(low,19000,true))
        assertEquals(RESUME,s.update(low,24000,true))
    }
    @Test fun quickStart() {
        s.update(t.copy(droppedFrames=0),0,true)
        assertEquals(6L,s.remaining(0))
        assertEquals(RESUME,s.update(t.copy(paused=true),6000,true))
    }
    @Test fun noReattach() {
        assertEquals(NONE,s.update(t.copy(totalFrames=2000),0,true))
    }
}
