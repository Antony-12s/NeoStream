package com.neostream.app.ui

import com.neostream.app.model.PlaybackTelemetry

/** One bounded warm-up per Netflix title. Only resume a confirmed pause we requested. */
internal class StartupBuffer {
    enum class Action { NONE, PAUSE, RESUME }
    private var title = ""
    private var done = false
    private var request = -1L
    private var target = 0L
    private var anchor = 0L
    var confirmed = false
        private set
    val active get() = request >= 0
    fun remaining(now: Long) = ((target - now + 999) / 1000).coerceAtLeast(0)

    fun cancel() {
        if (title.isNotEmpty()) done = true
        request = -1L
        confirmed = false
    }

    fun update(t: PlaybackTelemetry, now: Long, allowed: Boolean): Action {
        if (!allowed || !t.url.contains("/watch/") || t.playerActive != true || t.durationSec < 60) {
            if (active) cancel()
            return Action.NONE
        }
        if (title != t.url) {
            cancel()
            title = t.url
            done = false
        }
        if (active) {
            if (!t.paused) {
                if (confirmed || now-request > 5000) cancel()
                return Action.NONE
            }
            if (confirmed && kotlin.math.abs(t.currentTimeSec-anchor) > 2) {
                cancel()
                return Action.NONE
            }
            if (!confirmed) {
                anchor = t.currentTimeSec
                confirmed = true
            }
            if (now >= target && ((t.bufferedSec >= 12 && t.readyState >= 3) || now-request >= 24000)) {
                cancel()
                return Action.RESUME
            }
            return Action.NONE
        }
        if (done || t.paused || t.videoHeight <= 0 || t.readyState < 2 || t.totalFrames < 24) return Action.NONE
        done = true
        if (t.totalFrames > 420) return Action.NONE // Reattached to an already playing title.
        request = now
        target = now + when {
            t.droppedFrames * 20 >= t.totalFrames || t.bufferedSec < 15 -> 18000L
            t.droppedFrames * 50 >= t.totalFrames || t.bufferedSec < 25 -> 12000L
            else -> 6000L
        }
        return Action.PAUSE
    }
}
