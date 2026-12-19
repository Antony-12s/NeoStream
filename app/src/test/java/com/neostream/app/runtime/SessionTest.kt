package com.neostream.app.runtime

import com.neostream.app.model.MediaStatsParser
import com.neostream.app.model.StreamingService
import org.junit.Assert.*
import org.junit.Test

class SessionTest {
    @Test fun trustedMovieLinks() {
        val paths = listOf("www.netflix.com/watch/321", "www.disneyplus.com/play/123",
            "play.max.com/video/456", "www.primevideo.com/detail/abc")
        StreamingService.entries.zip(paths).forEach { (s,path) ->
            assertTrue(Sessions.allowed(s,"https://$path"))
            assertFalse(Sessions.allowed(s,s.homeUrl))
            assertFalse(Sessions.allowed(s,"https://$path?token=a"))
            assertFalse(Sessions.allowed(s,"http://$path"))
        }
    }

    @Test fun wrongServiceOrHost() {
        for (url in listOf("https://www.disneyplus.com/play/1","https://netflix.com.example.org/watch",
            "https://othernetflix.com/watch","https://user@netflix.com/watch"))
            assertFalse(Sessions.allowed(StreamingService.NETFLIX,url))
    }

    @Test fun playbackTransitions() {
        assertEquals(true, MediaStatsParser.parseTelemetryJson("""{"isPlayerActive":true}""")?.playerActive)
        assertEquals(false, MediaStatsParser.parseTelemetryJson("""{"isPlayerActive":false}""")?.playerActive)
        assertNull(MediaStatsParser.parseTelemetryJson("{}")?.playerActive)
    }

    @Test fun noRestartDuringPause() {
        val m = StallMonitor()
        assertFalse(m.tick(0,true,10,100))
        assertFalse(m.tick(35000,false,10,35000))
        assertFalse(m.tick(37000,true,11,37000))
    }

    @Test fun progressStallAndCooldown() {
        val m = StallMonitor()
        assertFalse(m.tick(0,true,60,10))
        assertFalse(m.tick(29999,true,60,10))
        assertTrue(m.tick(30000,true,60,10))
        assertFalse(m.tick(60000,true,60,10))
        assertTrue(m.tick(150000,true,60,10))
    }

    @Test fun frozenFrameWithAudioProgress() {
        val m = StallMonitor()
        assertFalse(m.tick(1,true,15,0))
        assertTrue(m.tick(32000,true,47,31000))
    }
}
