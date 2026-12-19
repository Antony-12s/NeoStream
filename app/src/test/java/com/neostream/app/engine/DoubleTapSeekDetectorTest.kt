package com.neostream.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DoubleTapSeekDetectorTest {

    @Test
    fun doubleTapLeftRewinds10sAndDoubleTapRightForwards10s() {
        var now = 1_000L
        val detector = DoubleTapSeekDetector(clockMs = { now })

        // Left zone (<= 35% of 1000px)
        assertNull(detector.onTapUp(180f, 300f, 1000))
        now += 180L
        assertEquals(DoubleTapSeekAction.REWIND_10S, detector.onTapUp(190f, 305f, 1000))

        // Right zone (>= 65% of 1000px)
        now += 500L
        assertNull(detector.onTapUp(820f, 300f, 1000))
        now += 200L
        assertEquals(DoubleTapSeekAction.FORWARD_10S, detector.onTapUp(830f, 310f, 1000))
    }

    @Test
    fun centerZoneTimeoutAndDragCancellationDoNotTriggerSeek() {
        var now = 1_000L
        val detector = DoubleTapSeekDetector(clockMs = { now })

        // Center dead-zone (50%) must pass through to play/pause
        assertNull(detector.onTapUp(500f, 300f, 1000))
        now += 150L
        assertNull(detector.onTapUp(500f, 300f, 1000))

        // Timeout (> 320ms) resets pending tap
        now += 500L
        assertNull(detector.onTapUp(150f, 300f, 1000))
        now += 400L
        assertNull(detector.onTapUp(150f, 300f, 1000))

        // Direct timeline scrub / drag cancels double-tap cleanly
        now += 500L
        assertNull(detector.onTapUp(850f, 300f, 1000))
        detector.onDragDetected()
        now += 120L
        assertNull(detector.onTapUp(850f, 300f, 1000))
    }
}
