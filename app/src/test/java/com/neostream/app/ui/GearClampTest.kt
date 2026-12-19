package com.neostream.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GearClampTest {
    // S20 FE landscape: 2400x1080, cutout on the left (inset 80), nav inset right 0
    @Test
    fun landscapeRangeKeepsFullButtonInsideSafeArea() {
        val size = 123 // 44dp @ 2.8125
        val r = GearClamp.translationRange(
            rootWidth = 2400, rootHeight = 1080,
            safeLeft = 80, safeTop = 0, safeRight = 0, safeBottom = 0,
            btnWidth = size, btnHeight = size,
            layoutLeft = 80, layoutTop = 0
        )
        // absolute x in [80, 2400 - 0 - 123] => translation [0, 2197]
        assertEquals(0f, r.minX, 0f)
        assertEquals((2400 - size - 80).toFloat(), r.maxX, 0f)
        assertEquals(0f, r.minY, 0f)
        assertEquals((1080 - size).toFloat(), r.maxY, 0f)
    }

    @Test
    fun rightEdgeLeavesFullWidthNotSqueezed() {
        val size = 123
        val r = GearClamp.translationRange(2168, 1080, 0, 0, 0, 0, size, size, 0, 0)
        val rightEdge = r.maxX + size
        assertTrue(rightEdge <= 2168f)
        assertEquals(2168f, rightEdge, 0f)
    }

    @Test
    fun safeInsetsOnAllSidesAreRespected() {
        val r = GearClamp.translationRange(1000, 600, 40, 30, 50, 20, 100, 100, 40, 30)
        assertEquals(0f, r.minX, 0f)
        assertEquals(1000f - 50f - 100f - 40f, r.maxX, 0f)
        assertEquals(0f, r.minY, 0f)
        assertEquals(600f - 20f - 100f - 30f, r.maxY, 0f)
    }
}
