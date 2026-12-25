package com.neostream.app.engine

import org.junit.Assert.*
import org.junit.Test

class FrameSlotsTest {
    @Test fun tripleBufferCyclesLatest() {
        val offsets = (1..7).map { FrameSlots.offset(3,2*it,348,100) }
        assertEquals(listOf(48,148,248,48,148,248,48),offsets)
        assertEquals(248,FrameSlots.offset(3,6,348,40))
    }
    @Test fun rejectsInvalidHeaders() {
        for (seq in listOf(-2,0,1,3)) assertEquals(-1,FrameSlots.offset(3,seq,348,100))
        assertEquals(-1,FrameSlots.offset(3,4,347,99))
        assertEquals(-1,FrameSlots.offset(3,4,348,101))
        assertEquals(-1,FrameSlots.offset(4,4,348,100))
    }
    @Test fun partialOnlyWhenContinuousAndInside() {
        assertEquals(FrameSlots.Damage(3,7,5,2),FrameSlots.damage(4,6,16,16,3,7,8,9))
        for (last in listOf(-1,0,2,6)) assertNull(FrameSlots.damage(last,6,16,16,3,7,8,9))
        assertNull(FrameSlots.damage(4,6,16,16,0,0,16,16))
        assertNull(FrameSlots.damage(4,6,16,16,0,0,17,8))
        assertNull(FrameSlots.damage(4,6,16,16,8,0,8,8))
    }
    @Test fun panel60HzDoesNotRoundDown24Or25() {
        for (fps in listOf(20,24,25,30,50,60)) {
            var deadline = 0L
            val ticks = (0 until 600).filter {
                val now = 1_000_000_000L + it*1_000_000_000L/60
                (now+8_333_333 >= deadline).also { due ->
                    if (due) deadline = FrameSlots.nextDue(deadline,now,fps)
                }
            }
            assertEquals(fps*10,ticks.size)
            if (fps == 24) assertEquals(setOf(2,3),ticks.zipWithNext { a,b -> b-a }.toSet())
        }
    }
    @Test fun idleResetsPhase() {
        assertEquals(2_041_666_666L, FrameSlots.nextDue(1_000_000_000L,2_000_000_000L,24))
    }
}
