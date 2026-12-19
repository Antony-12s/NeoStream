package com.neostream.app.engine

import kotlin.math.abs

enum class DoubleTapSeekAction(val deltaSeconds: Int, val label: String) {
    REWIND_10S(-10, "-10s"),
    FORWARD_10S(10, "+10s")
}

/**
 * Pure Double-Tap Left/Right (-10s / +10s) detector.
 *
 * Strictly forbids edge-swipe brightness or volume gestures so horizontal/vertical drags
 * pass straight through to the web video timeline/scrubber and catalog APZ scroll.
 */
class DoubleTapSeekDetector(
    private val maxTapIntervalMs: Long = 320L,
    private val maxTapDistancePx: Float = 96f,
    private val leftZoneFraction: Float = 0.35f,
    private val rightZoneStartFraction: Float = 0.65f,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private var lastTapTimeMs: Long = 0L
    private var lastTapX: Float = -1f
    private var lastTapY: Float = -1f
    private var lastTapZone: DoubleTapSeekAction? = null

    fun onTapUp(x: Float, y: Float, viewportWidth: Int): DoubleTapSeekAction? {
        if (viewportWidth <= 0) return null

        val fraction = (x / viewportWidth.toFloat()).coerceIn(0f, 1f)
        val zone = when {
            fraction <= leftZoneFraction -> DoubleTapSeekAction.REWIND_10S
            fraction >= rightZoneStartFraction -> DoubleTapSeekAction.FORWARD_10S
            else -> null
        }

        if (zone == null) {
            reset()
            return null
        }

        val now = clockMs()
        val withinTime = (now - lastTapTimeMs) in 1L..maxTapIntervalMs
        val withinDistance = abs(x - lastTapX) <= maxTapDistancePx && abs(y - lastTapY) <= maxTapDistancePx

        return if (lastTapZone == zone && withinTime && withinDistance) {
            reset()
            zone
        } else {
            lastTapTimeMs = now
            lastTapX = x
            lastTapY = y
            lastTapZone = zone
            null
        }
    }

    /**
     * Any drag/scroll movement cancels pending double-tap so direct timeline scrubbing
     * and APZ scrolling are never interfered with (and zero edge-swipe volume/brightness).
     */
    fun onDragDetected() {
        reset()
    }

    fun reset() {
        lastTapTimeMs = 0L
        lastTapX = -1f
        lastTapY = -1f
        lastTapZone = null
    }
}
