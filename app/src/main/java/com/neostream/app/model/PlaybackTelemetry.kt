package com.neostream.app.model

import org.json.JSONObject

data class PlaybackTelemetry(
    val url: String = "",
    val isHome: Boolean = true,
    val title: String = "",
    val posterUrl: String = "",
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val currentTimeSec: Long = 0L,
    val durationSec: Long = 0L,
    val paused: Boolean = true,
    val playerActive: Boolean? = null,
    val droppedFrames: Long = 0L,
    val totalFrames: Long = 0L,
    val fps: Float = 0f,
    val bufferedSec: Int = -1,
    val readyState: Int = 0,
    val shmLatencyMs: Float = 0f
) {
    val resolutionLabel: String
        get() = if (videoWidth > 0 && videoHeight > 0) {
            "${videoWidth}×${videoHeight}"
        } else {
            "—"
        }

    val qualityTierLabel: String
        get() = when {
            videoHeight >= 2160 -> "4K UHD"
            videoHeight >= 1080 -> "1080p FHD"
            videoHeight >= 720 -> "720p HD"
            videoHeight > 0 -> "${videoHeight}p SD"
            else -> "Standby"
        }
}

object MediaStatsParser {
    fun parseTelemetryJson(rawJson: String): PlaybackTelemetry? {
        if (rawJson.isBlank()) return null
        return try {
            val json = JSONObject(rawJson)
            PlaybackTelemetry(
                url = json.optString("url", ""),
                isHome = json.optBoolean("isHome", true),
                title = json.optString("title", ""),
                posterUrl = json.optString("posterUrl", ""),
                videoWidth = json.optInt("videoWidth", 0).coerceAtLeast(0),
                videoHeight = json.optInt("videoHeight", 0).coerceAtLeast(0),
                currentTimeSec = json.optLong("currentTimeSec", 0L).coerceAtLeast(0L),
                durationSec = json.optLong("durationSec", 0L).coerceAtLeast(0L),
                playerActive = if (json.has("isPlayerActive")) json.optBoolean("isPlayerActive") else null,
                paused = json.optBoolean("paused", true),
                droppedFrames = json.optLong("droppedFrames", 0L).coerceAtLeast(0L),
                totalFrames = json.optLong("totalFrames", 0L).coerceAtLeast(0L),
                fps = json.optDouble("fps", 0.0).toFloat().coerceAtLeast(0f),
                bufferedSec = json.optInt("bufferedSec", -1).coerceAtLeast(-1),
                readyState = json.optInt("readyState", 0).coerceIn(0,4),
                shmLatencyMs = json.optDouble("shmLatencyMs", 0.0).toFloat().coerceAtLeast(0f)
            )
        } catch (_: Exception) {
            null
        }
    }

    fun formatTimecode(seconds: Long): String {
        val safe = seconds.coerceAtLeast(0L)
        val hours = safe / 3600L
        val mins = (safe % 3600L) / 60L
        val secs = safe % 60L
        return if (hours > 0L) {
            String.format("%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format("%02d:%02d", mins, secs)
        }
    }
}
