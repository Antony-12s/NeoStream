package com.neostream.app.model

enum class UiScaleOption(
    val id: String,
    val label: String,
    val percent: Int
) {
    AUTO("auto", "AUTO", 0),
    SCALE_100("100", "100%", 100),
    SCALE_125("125", "125%", 125),
    SCALE_150("150", "150%", 150);

    fun resolveEffectivePercent(isLandscapeCarDisplay: Boolean): Int {
        return when (this) {
            AUTO -> if (isLandscapeCarDisplay) 125 else 100
            else -> percent
        }
    }

    /**
     * Effective percent for the current page context (option A1 Auto-Zoom):
     * - AUTO while the video player is active -> [AUTO_PLAYBACK_PERCENT] (100 %), so Firefox's
     *   window.innerHeight stays >= 720 CSS px and Netflix ABR is not capped at 480p / 540p.
     * - AUTO while browsing -> [resolveEffectivePercent] (125 % on a landscape car display).
     * - A manual 100 / 125 / 150 % choice is always respected (never auto-changed).
     */
    fun resolvePercentForPlayerState(isLandscapeCarDisplay: Boolean, playerActive: Boolean): Int {
        return if (this == AUTO && playerActive) AUTO_PLAYBACK_PERCENT
        else resolveEffectivePercent(isLandscapeCarDisplay)
    }

    companion object {
        /** AUTO scale used while the video player is active. */
        const val AUTO_PLAYBACK_PERCENT = 100

        fun fromId(id: String?): UiScaleOption {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO
        }
    }
}

/**
 * Dedupe gate for the x11bridge `ui_scale` command (each send replays Ctrl+0 / Ctrl+= keystrokes,
 * so a repeated PLAYER_ACTIVE state must not re-zoom). Pure, unit-testable.
 */
class UiScaleSendGate(initialPercent: Int = -1) {
    var lastSentPercent: Int = initialPercent
        private set

    /** Returns true (and records [percent]) when it differs from the last sent value or [force]. */
    fun shouldSend(percent: Int, force: Boolean = false): Boolean {
        if (!force && percent == lastSentPercent) return false
        lastSentPercent = percent
        return true
    }

    fun reset(percent: Int = -1) {
        lastSentPercent = percent
    }
}

enum class ViewportPreset(
    val id: String,
    val label: String,
    val width: Int,
    val height: Int
) {
    AUTO("auto", "AUTO", 0, 0),
    HD_720P("720p", "1280×720", 1280, 720),
    FHD_1080P("1080p", "1920×1080", 1920, 1080);

    fun resolveDimensions(surfaceWidth: Int, surfaceHeight: Int): Pair<Int, Int> {
        return when (this) {
            AUTO -> {
                val w = if (surfaceWidth > 0) surfaceWidth else 1280
                val h = if (surfaceHeight > 0) surfaceHeight else 720
                w to h
            }
            else -> width to height
        }
    }

    companion object {
        fun fromId(id: String?): ViewportPreset {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO
        }
    }
}

enum class VideoZoomMode(
    val id: String,
    val shortTag: String
) {
    FIT("fit", "FIT"),
    FILL("fill", "FILL"),
    CINEMA("cinema", "CINEMA");

    companion object {
        fun fromId(id: String?): VideoZoomMode {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: FIT
        }
    }
}

enum class EngineState {
    PREVIEW_DEMO,
    READY,
    RUNNING,
    STOPPED
}
