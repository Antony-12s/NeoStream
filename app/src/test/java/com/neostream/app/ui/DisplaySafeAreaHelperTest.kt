package com.neostream.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplaySafeAreaHelperTest {

    @Test
    fun standardDeviceUsesSystemWindowInsetsWithoutLandscapeLock() {
        val insets = DisplaySafeAreaHelper.computeSafeAreaPx(
            systemStartPx = 0,
            systemTopPx = 96,
            systemEndPx = 0,
            systemBottomPx = 72,
            density = 3.0f,
            useEx5Profile = false
        )

        assertEquals(0, insets.startPx)
        assertEquals(96, insets.topPx)
        assertEquals(0, insets.endPx)
        assertEquals(72, insets.bottomPx)
        assertFalse(insets.lockLandscape)
        assertFalse(insets.isEx5Profile)
    }

    @Test
    fun geelyEx5ProfileApplies24Start80End16Top24BottomDpAndLocksLandscape() {
        assertTrue(DisplaySafeAreaHelper.isGeelyEx5Device(detectedUserId = 11))
        assertTrue(DisplaySafeAreaHelper.isGeelyEx5Device(manufacturer = "Geely", brand = "FlymeAuto", model = "EX5"))
        assertFalse(DisplaySafeAreaHelper.isGeelyEx5Device(manufacturer = "Samsung", brand = "samsung", model = "SM-G781B", detectedUserId = 0))

        val density = 2.0f
        val insets = DisplaySafeAreaHelper.computeSafeAreaPx(
            systemStartPx = 10,
            systemTopPx = 12,
            systemEndPx = 20,
            systemBottomPx = 10,
            density = density,
            useEx5Profile = true
        )

        assertEquals(48, insets.startPx)  // 24dp * 2
        assertEquals(160, insets.endPx)   // 80dp * 2
        assertEquals(32, insets.topPx)    // 16dp * 2
        assertEquals(48, insets.bottomPx) // 24dp * 2
        assertTrue(insets.lockLandscape)
        assertTrue(insets.isEx5Profile)
    }

    private val zero = SafeAreaPaddingPx(0, 0, 0, 0)

    @Test
    fun phonePortraitReservesStatusCutoutAndNavWithBuffers() {
        val p = DisplaySafeAreaHelper.computeAppliedPadding(
            SafeAreaMode.PHONE_PORTRAIT,
            bars = SafeAreaPaddingPx(0, 80, 0, 48),
            cutout = SafeAreaPaddingPx(0, 90, 0, 0),
            density = 3f, windowHeightPx = 2400, realDisplayHeightPx = 2400
        )
        assertEquals(SafeAreaPaddingPx(0, 102, 0, 60), p) // max(80,90,84)+12, max(48,48)+12
    }

    @Test
    fun phoneLandscapeAvoidsSideCutoutAndNav() {
        val p = DisplaySafeAreaHelper.computeAppliedPadding(
            SafeAreaMode.PHONE_LANDSCAPE,
            bars = SafeAreaPaddingPx(0, 0, 126, 0),
            cutout = SafeAreaPaddingPx(90, 0, 0, 0),
            density = 3f, windowHeightPx = 1080, realDisplayHeightPx = 1080
        )
        assertEquals(SafeAreaPaddingPx(102, 48, 138, 24), p)
    }

    @Test
    fun automotiveUsesBufferWhenOsReservedBarsAndFallbackWhenFullHeight() {
        val reserved = DisplaySafeAreaHelper.computeAppliedPadding(
            SafeAreaMode.AUTO_LANDSCAPE, zero, zero,
            density = 1.5f, windowHeightPx = 1000, realDisplayHeightPx = 1200
        )
        assertEquals(SafeAreaPaddingPx(12, 12, 12, 15), reserved)

        val full = DisplaySafeAreaHelper.computeAppliedPadding(
            SafeAreaMode.AUTO_LANDSCAPE, zero, zero,
            density = 1.5f, windowHeightPx = 1200, realDisplayHeightPx = 1200
        )
        assertEquals(SafeAreaPaddingPx(12, 84, 12, 126), full) // max(84,72), max(126,108)

        val withInsets = DisplaySafeAreaHelper.computeAppliedPadding(
            SafeAreaMode.AUTO_LANDSCAPE, SafeAreaPaddingPx(0, 40, 30, 60), zero,
            density = 1.5f, windowHeightPx = 1200, realDisplayHeightPx = 1200
        )
        assertEquals(SafeAreaPaddingPx(12, 52, 30, 72), withInsets)
    }

    @Test
    fun largeScreenDetection() {
        assertTrue(DisplaySafeAreaHelper.isAutomotiveOrLargeScreen(true, 360, 640))
        assertTrue(DisplaySafeAreaHelper.isAutomotiveOrLargeScreen(false, 600, 840))
        assertFalse(DisplaySafeAreaHelper.isAutomotiveOrLargeScreen(false, 411, 914))
    }

    @Test
    fun containerPaddingsFullBleedOnlyInPhoneLandscapeAndPreservedOnAutoLandscape() {
        val sample = SafeAreaPaddingPx(156, 72, 100, 24)

        val (phoneLandSurface, phoneLandHud) = DisplaySafeAreaHelper.resolveContainerPaddings(
            SafeAreaMode.PHONE_LANDSCAPE, sample
        )
        assertEquals(zero, phoneLandSurface)
        assertEquals(sample, phoneLandHud)

        val (autoSurface, autoHud) = DisplaySafeAreaHelper.resolveContainerPaddings(
            SafeAreaMode.AUTO_LANDSCAPE, sample
        )
        assertEquals(sample, autoSurface)
        assertEquals(zero, autoHud)

        val (portraitSurface, portraitHud) = DisplaySafeAreaHelper.resolveContainerPaddings(
            SafeAreaMode.PHONE_PORTRAIT, sample
        )
        assertEquals(sample, portraitSurface)
        assertEquals(zero, portraitHud)
    }
}
