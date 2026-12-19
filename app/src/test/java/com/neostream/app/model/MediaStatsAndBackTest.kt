package com.neostream.app.model

import com.neostream.app.engine.BackDecision
import com.neostream.app.engine.SmartBackHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MediaStatsAndBackTest {

    @Test
    fun parsesRealVideoResolutionAndQualityTiersFromTelemetryJson() {
        val json = """
            {
              "url": "https://www.netflix.com/watch/81435684",
              "isHome": false,
              "title": "Stranger Things",
              "posterUrl": "https://img.example/st.jpg",
              "videoWidth": 1920,
              "videoHeight": 1080,
              "currentTimeSec": 1245,
              "durationSec": 3600,
              "paused": false,
              "droppedFrames": 2,
              "totalFrames": 37350,
              "fps": 29.97,
              "shmLatencyMs": 1.4
            }
        """.trimIndent()

        val telemetry = MediaStatsParser.parseTelemetryJson(json)
        assertNotNull(telemetry)
        assertEquals("1920×1080", telemetry!!.resolutionLabel)
        assertEquals("1080p FHD", telemetry.qualityTierLabel)
        assertEquals(1245L, telemetry.currentTimeSec)
        assertEquals(3600L, telemetry.durationSec)
        assertEquals("20:45", MediaStatsParser.formatTimecode(1245L))
        assertEquals("1:00:00", MediaStatsParser.formatTimecode(3600L))
        assertNull(MediaStatsParser.parseTelemetryJson("not-json"))
    }

    @Test
    fun smartBackRequiresDoublePressWithin1500msAtServiceHome() {
        var now = 10_000L
        val handler = SmartBackHandler(confirmWindowMs = 1_500L, clockMs = { now })

        // Deep web page -> send browser back directly
        assertEquals(BackDecision.NAVIGATE_WEB_BACK, handler.onBackPressed(isAtServiceHome = false))

        // At home -> 1st press prompts confirmation
        assertEquals(BackDecision.PROMPT_CONFIRM_EXIT, handler.onBackPressed(isAtServiceHome = true))

        // 2nd press after 1600ms -> expired window, prompts again
        now += 1_600L
        assertEquals(BackDecision.PROMPT_CONFIRM_EXIT, handler.onBackPressed(isAtServiceHome = true))

        // 2nd press within 1200ms -> exits cleanly to Hub
        now += 1_200L
        assertEquals(BackDecision.EXIT_TO_HUB, handler.onBackPressed(isAtServiceHome = true))
    }
}
