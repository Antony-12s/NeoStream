package com.neostream.app.ui

import kotlin.math.roundToInt

/**
 * Pure (Android-free) Firefox viewport sizing used by PlayerActivity.resolveTargetViewport().
 *
 * - Phone (PHONE_LANDSCAPE / PHONE_PORTRAIT): long edge = canvas (S20 FE 1600 -> 1600x720), unchanged.
 * - Automotive (Geely EX5 AUTO_LANDSCAPE), option A1 "Min-720p":
 *     1. Start from a 1440 px long edge (cheap on CPU). If the matching height is already >= 720
 *        (EX5 2560x1600 panel: 2544x1360 -> 1440x770) keep it.
 *     2. Otherwise (EX5 2560x1440 panel: 2544x1225 / 2544x1184) lift the height to 720 and derive
 *        the width from the SurfaceView aspect (~1494..1546 px, <= canvas 1600), so the framebuffer
 *        aspect matches playerSurfaceView (< 0.5 %) and the hardware scaler stays on for
 *        FIT / FILL / CINEMA.
 *   Automotive portrait keeps the previous 1440 long-edge rule.
 */
object ViewportSizing {

    /** Base long edge for automotive viewports (the pre-A1 1440 canvas). */
    const val AUTOMOTIVE_BASE_EDGE = 1440

    /** Minimum Firefox viewport height on automotive landscape (keeps Netflix ABR at >= 720p). */
    const val AUTOMOTIVE_MIN_LANDSCAPE_HEIGHT = 720

    fun resolve(surfaceW: Int, surfaceH: Int, canvasSize: Int, isAutomotive: Boolean): Pair<Int, Int> {
        val w = surfaceW.coerceAtLeast(1)
        val h = surfaceH.coerceAtLeast(1)
        val canvas = canvasSize.coerceAtLeast(360)
        val isLand = w >= h

        if (!isAutomotive) {
            return longEdgeFit(w, h, canvas, isLand)
        }

        val base = AUTOMOTIVE_BASE_EDGE.coerceAtMost(canvas)
        if (!isLand) {
            return longEdgeFit(w, h, base, isLand = false)
        }

        val baseFit = longEdgeFit(w, h, base, isLand = true)
        if (baseFit.second >= AUTOMOTIVE_MIN_LANDSCAPE_HEIGHT) {
            return baseFit
        }

        val vpHeight = AUTOMOTIVE_MIN_LANDSCAPE_HEIGHT.coerceAtMost(canvas) and 0xFFFE
        val vpWidth = ((vpHeight.toFloat() * w / h).roundToInt().coerceIn(320, canvas)) and 0xFFFE
        return vpWidth to vpHeight
    }

    /** The original rule: long edge = [maxEdge], short edge from the surface aspect (even). */
    private fun longEdgeFit(w: Int, h: Int, maxEdge: Int, isLand: Boolean): Pair<Int, Int> {
        return if (isLand) {
            val scaledH = (maxEdge.toFloat() * h / w).roundToInt().coerceIn(360, maxEdge)
            maxEdge to (scaledH and 0xFFFE)
        } else {
            val scaledW = (maxEdge.toFloat() * w / h).roundToInt().coerceIn(360, maxEdge)
            (scaledW and 0xFFFE) to maxEdge
        }
    }
}
