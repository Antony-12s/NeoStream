package com.neostream.app.ui

// Measure browser video frames (including dropped frames), independently of SurfaceView swaps.
internal class PlaybackRate {
    private var start = -1L
    private var frames = 0L
    var estimate = 0
        private set
    private var fast = false
    private var cadence = 30

    fun reset() {
        start = -1L
        fast = false
        cadence = 30
        estimate = 0
    }

    fun sample(now: Long, total: Long, playing: Boolean) {
        if (!playing || total <= 0 || total < frames || now - start > 12000) reset()
        if (!playing || total <= 0) return
        if (start < 0) {
            start = now
            frames = total
            return
        }
        val elapsed = now - start
        if (elapsed < 4000) return
        estimate = kotlin.math.round((total - frames) * 1000.0 / elapsed).toInt().coerceIn(0, 240)
        fast = estimate >= if (fast) 36 else 42
        cadence = when {
            fast && estimate in 47..53 -> 50
            fast -> 60
            estimate in 22..24 -> 24
            estimate in 25..26 -> 25
            else -> 30
        }
        start = now
        frames = total
    }

    fun limit(high: Boolean, hot: Boolean) = when {
        hot -> 20
        high -> cadence
        else -> minOf(30, cadence)
    }
}
