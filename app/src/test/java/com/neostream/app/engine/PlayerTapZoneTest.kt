package com.neostream.app.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerTapZoneTest {
    private val h = 1000

    @Test
    fun centerIsVideoZone() {
        assertTrue(TouchInputRouter.isPlayerVideoZone(500f, h))
        assertTrue(TouchInputRouter.isPlayerVideoZone(160f, h))
        assertTrue(TouchInputRouter.isPlayerVideoZone(770f, h))
    }

    @Test
    fun bottom22PercentControlBarAndTop15PercentBackZoneAreNotVideoZone() {
        assertFalse(TouchInputRouter.isPlayerVideoZone(780f, h))
        assertFalse(TouchInputRouter.isPlayerVideoZone(950f, h))
        assertFalse(TouchInputRouter.isPlayerVideoZone(100f, h))
        assertFalse(TouchInputRouter.isPlayerVideoZone(0f, h))
    }
}
