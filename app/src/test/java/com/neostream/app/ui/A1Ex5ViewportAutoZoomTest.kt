package com.neostream.app.ui

import com.neostream.app.engine.TouchInputRouter
import com.neostream.app.engine.VideoZoomTransform
import com.neostream.app.model.UiScaleOption
import com.neostream.app.model.UiScaleSendGate
import com.neostream.app.model.VideoZoomMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

/** Option A1: EX5 Min-720p viewport + AUTO playback zoom + Netflix Stats key payload. */
class A1Ex5ViewportAutoZoomTest {

    /** ShmFramePipeline.HW_SCALER_ASPECT_TOLERANCE */
    private val hwTolerance = 0.02f

    private val automotiveCanvas = DisplaySafeAreaHelper.canvasSizeFor(isAutomotive = true)
    private val phoneCanvas = DisplaySafeAreaHelper.canvasSizeFor(isAutomotive = false)

    private fun assertHwScalerForAllModes(vpW: Int, vpH: Int, viewW: Int, viewH: Int) {
        for (mode in VideoZoomMode.entries) {
            val crop = VideoZoomTransform.computeSourceCrop(mode, vpW, vpH, viewW, viewH)
            assertTrue(
                "hw_scaler must stay on for $mode (vp=${vpW}x$vpH view=${viewW}x$viewH crop=$crop)",
                VideoZoomTransform.canUseHardwareScaler(crop, viewW, viewH, hwTolerance)
            )
        }
    }

    private fun aspectError(vpW: Int, vpH: Int, viewW: Int, viewH: Int): Float {
        val a = vpW.toFloat() / vpH
        val b = viewW.toFloat() / viewH
        return abs(a - b) / b
    }

    @Test
    fun automotiveCanvasCeilingIs1600AndPhoneUnchanged() {
        assertEquals(1600, DisplaySafeAreaHelper.CANVAS_SIZE_AUTOMOTIVE)
        assertEquals(1600, automotiveCanvas)
        assertEquals(1600, phoneCanvas)
    }

    @Test
    fun ex5_2560x1440_fallbackSurfaceLiftsTo720() {
        val (w, h) = ViewportSizing.resolve(2544, 1225, automotiveCanvas, isAutomotive = true)
        // 720 * 2544 / 1225 = 1495.3 -> 1495 -> even 1494 (formula ((720f*W/H).roundToInt()) and 0xFFFE)
        assertEquals(1494, w)
        assertEquals(720, h)
        assertTrue(w <= 1600)
        assertTrue(aspectError(w, h, 2544, 1225) < 0.005f)
        assertHwScalerForAllModes(w, h, 2544, 1225)
    }

    @Test
    fun ex5_2560x1440_thickBarsSurfaceLiftsTo720() {
        val (w, h) = ViewportSizing.resolve(2544, 1184, automotiveCanvas, isAutomotive = true)
        assertEquals(1546, w)
        assertEquals(720, h)
        assertTrue(aspectError(w, h, 2544, 1184) < 0.005f)
        assertHwScalerForAllModes(w, h, 2544, 1184)
    }

    @Test
    fun ex5_2560x1600_keeps1440Base() {
        val (w, h) = ViewportSizing.resolve(2544, 1360, automotiveCanvas, isAutomotive = true)
        assertEquals(1440, w)
        assertEquals(770, h)
        assertHwScalerForAllModes(w, h, 2544, 1360)
    }

    @Test
    fun automotiveLandscapeAlwaysAtLeast720HighAndWithinCanvas() {
        // Realistic EX5 surfaces (2560x1440 .. 2560x1600 panels minus car bars); below ~1146 px the
        // 720 p width would exceed the 1600 ceiling.
        for (sh in 1150..1500 step 7) {
            val (w, h) = ViewportSizing.resolve(2544, sh, automotiveCanvas, isAutomotive = true)
            assertTrue("h=$h for 2544x$sh", h >= 720)
            assertTrue("w=$w for 2544x$sh", w in 320..1600)
            assertEquals(0, w % 2)
            assertEquals(0, h % 2)
            assertHwScalerForAllModes(w, h, 2544, sh)
        }
    }

    /** The pre-A1 rule, kept as a reference to prove the phone path is byte-identical. */
    private fun legacyResolve(w: Int, h: Int, maxEdge: Int): Pair<Int, Int> {
        return if (w >= h) {
            val scaledH = (maxEdge.toFloat() * h / w).roundToInt().coerceIn(360, maxEdge)
            maxEdge to (scaledH and 0xFFFE)
        } else {
            val scaledW = (maxEdge.toFloat() * w / h).roundToInt().coerceIn(360, maxEdge)
            (scaledW and 0xFFFE) to maxEdge
        }
    }

    @Test
    fun s20FePhoneLandscapeAndPortraitUnchanged() {
        assertEquals(1600 to 720, ViewportSizing.resolve(2400, 1080, phoneCanvas, isAutomotive = false))
        assertHwScalerForAllModes(1600, 720, 2400, 1080)
        val sizes = listOf(2400 to 1080, 1080 to 2400, 1080 to 2205, 2205 to 1080, 1080 to 2274, 1600 to 720)
        for ((w, h) in sizes) {
            assertEquals(legacyResolve(w, h, 1600), ViewportSizing.resolve(w, h, phoneCanvas, isAutomotive = false))
        }
    }

    @Test
    fun automotivePortraitKeepsLegacy1440Rule() {
        assertEquals(legacyResolve(1225, 2544, 1440), ViewportSizing.resolve(1225, 2544, automotiveCanvas, isAutomotive = true))
    }

    // ---- Auto-Zoom (AUTO 125% browse -> 100% playback) ----

    @Test
    fun autoScaleDropsTo100WhilePlayerActiveOnly() {
        assertEquals(100, UiScaleOption.AUTO.resolvePercentForPlayerState(isLandscapeCarDisplay = true, playerActive = true))
        assertEquals(125, UiScaleOption.AUTO.resolvePercentForPlayerState(isLandscapeCarDisplay = true, playerActive = false))
        assertEquals(100, UiScaleOption.AUTO.resolvePercentForPlayerState(isLandscapeCarDisplay = false, playerActive = false))
    }

    @Test
    fun manualScaleIsNeverAutoChanged() {
        for (active in listOf(true, false)) {
            for (land in listOf(true, false)) {
                assertEquals(100, UiScaleOption.SCALE_100.resolvePercentForPlayerState(land, active))
                assertEquals(125, UiScaleOption.SCALE_125.resolvePercentForPlayerState(land, active))
                assertEquals(150, UiScaleOption.SCALE_150.resolvePercentForPlayerState(land, active))
            }
        }
    }

    @Test
    fun sendGateSuppressesRepeatedState() {
        val gate = UiScaleSendGate(initialPercent = 125)
        assertFalse(gate.shouldSend(125))          // browse at launch: Firefox already 125
        assertTrue(gate.shouldSend(100))           // PLAYER_ACTIVE=true
        assertFalse(gate.shouldSend(100))          // duplicate PLAYER_ACTIVE=true
        assertTrue(gate.shouldSend(125))           // PLAYER_ACTIVE=false
        assertFalse(gate.shouldSend(125))
        assertTrue(gate.shouldSend(125, force = true))
        assertEquals(125, gate.lastSentPercent)
    }

    // ---- Netflix Stats key payload ----

    @Test
    fun netflixStatsKeyPayloadUsesNameField() {
        assertEquals(
            "{\"cmd\":\"key\",\"name\":\"d\",\"mods\":\"ctrl+alt+shift\"}",
            TouchInputRouter.buildKeyCommandJson("d", "ctrl+alt+shift")
        )
        assertEquals("{\"cmd\":\"key\",\"name\":\"Return\"}", TouchInputRouter.buildKeyCommandJson("Return"))
        assertEquals("{\"cmd\":\"key\",\"name\":\"a\\\"b\"}", TouchInputRouter.buildKeyCommandJson("a\"b", "  "))
    }
}
