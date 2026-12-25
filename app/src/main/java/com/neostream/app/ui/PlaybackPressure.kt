package com.neostream.app.ui

import com.neostream.app.model.PlaybackTelemetry

/** Observe genuine browser counters. Never seek, reload, or change the media clock. */
internal class PlaybackPressure {
    private var source = ""
    private var frames = 0L
    private var dropped = 0L
    private var slowWindows = 0
    private var easeUntil = 0L
    private var nextAllowed = 0L
    var easing = false
        private set

    // Keep the source cadence during transient pressure. Only heat or startup can request 20.
    fun target(source: Int, preparing: Boolean, hot: Boolean): Int =
        if (preparing || hot) 20 else source

    fun sample(now: Long, t: PlaybackTelemetry, enabled: Boolean, minHeight: Int = 720) {
        if (!enabled || t.url != source || t.totalFrames < frames || t.droppedFrames < dropped) {
            source = t.url
            frames = t.totalFrames
            dropped = t.droppedFrames
            easeUntil = 0
            nextAllowed = 0
            slowWindows = 0
        }
        if (!enabled || t.paused || t.videoHeight < minHeight || t.readyState < 3) {
            frames = t.totalFrames
            dropped = t.droppedFrames
            slowWindows = 0
            easeUntil = 0
            easing = false
            return
        }
        val count = t.totalFrames - frames
        if (count >= 24) {
            val missed = t.droppedFrames - dropped
            frames = t.totalFrames
            dropped = t.droppedFrames
            slowWindows = if (missed * 100 >= count * 4) slowWindows + 1 else 0
            if (now >= nextAllowed && (slowWindows >= 2 || missed * 100 >= count * 12)) {
                easeUntil = now + 9000
                nextAllowed = now + 30000
                slowWindows = 0
            }
        }
        easing = now < easeUntil
    }
}
