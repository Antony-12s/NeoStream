package com.neostream.app.engine

import org.junit.Assert.*
import org.junit.Test

class UpscaleTest {
    @Test fun scalesOnlySuitableSurfaces() {
        assertTrue(Upscale.useFullHdBuffer(2544,1328,true,1))
        assertFalse(Upscale.useFullHdBuffer(2544,1328,false,1))
        assertFalse(Upscale.useFullHdBuffer(2544,1328,true,0))
        assertFalse(Upscale.useFullHdBuffer(1280,720,true,1))
    }

    @Test fun avoidsSharpeningBlocksAndMenus() {
        assertTrue(Upscale.gain(1,432,false) < Upscale.gain(1,720,false))
        assertEquals(0f,Upscale.gain(1,0,false),0f)
        assertEquals(0f,Upscale.gain(2,720,true),0f)
        assertEquals(0f,Upscale.gain(0,720,false),0f)
    }
}
