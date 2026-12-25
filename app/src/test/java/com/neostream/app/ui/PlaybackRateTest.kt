package com.neostream.app.ui

import org.junit.Test
import org.junit.Assert.*
import com.neostream.app.runtime.FirefoxProfileConfigBuilder

class PlaybackRateTest {
    @Test fun onlyHighRateSourcesBoost() {
        val r = PlaybackRate()
        r.sample(0, 10, true)
        r.sample(4000, 106, true)
        assertEquals(24, r.estimate)
        assertEquals(24, r.limit(true,false))
        r.sample(8000, 346, true)
        assertEquals(60, r.limit(true,false))
        assertEquals(30, r.limit(false,false))
        assertEquals(20, r.limit(true,true))
        r.sample(12000, 498, true)
        assertEquals(60, r.limit(true,false))
        r.sample(16000, 618, true)
        assertEquals(30, r.limit(true,false))
        r.sample(20000, 858, true)
        r.sample(21000, 4, true)
        assertEquals(30, r.limit(true,false))
        r.sample(25000, 204, true)
        assertEquals(50, r.limit(true,false))
        r.sample(26000, 204, false)
        assertEquals(30, r.limit(true,false))
    }

    @Test fun slotsAndCadence() {
        val slots = com.neostream.app.engine.FrameSlots
        assertEquals(32,slots.offset(2,2,232,100))
        assertEquals(132,slots.offset(2,4,232,100))
        assertEquals(32,slots.offset(2,6,232,96))
        assertEquals(-1,slots.offset(2,5,232,100))
        assertEquals(-1,slots.offset(2,6,232,101))
        assertEquals(32,slots.offset(1,4,232,200))
        val rate = PlaybackRate()
        rate.sample(1000,10,true)
        rate.sample(5000,110,true)
        assertEquals(25,rate.limit(false,false))
        assertEquals(20,rate.limit(true,true))
    }

    @Test fun refreshProfile() {
        assertTrue(FirefoxProfileConfigBuilder.buildUserJs().contains("""layout.frame_rate", 30);"""))
        assertTrue(FirefoxProfileConfigBuilder.buildUserJs(highRefresh=true).contains("""layout.frame_rate", 60);"""))
    }
}
