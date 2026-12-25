package com.neostream.app.runtime

import android.content.Context
import com.neostream.app.model.PlaybackTelemetry
import com.neostream.app.model.StreamingService
import org.json.JSONObject
import java.net.URI

object Sessions {
    fun prefs(c: Context) = c.getSharedPreferences("session_mode", 0)
    fun guest(c: Context) = prefs(c).getBoolean("guest", false)
    fun options(c: Context) = c.getSharedPreferences(if (guest(c)) "visitor_options" else "owner_options", 0)
    @Volatile var resume: JSONObject? = null

    fun allowed(service: StreamingService, url: String): Boolean = runCatching {
        val uri = URI(url)
        val domains = when (service) {
            StreamingService.NETFLIX -> listOf("netflix.com")
            StreamingService.HBO_MAX -> listOf("max.com", "hbomax.com")
            StreamingService.DISNEY_PLUS -> listOf("disneyplus.com")
            StreamingService.PRIME_VIDEO -> listOf("primevideo.com")
        }
        uri.scheme == "https" && uri.port == -1 && uri.userInfo == null &&
            uri.query == null && uri.fragment == null && uri.path.length > 1 &&
            url != service.homeUrl && domains.any { uri.host == it || uri.host.endsWith(".$it") }
    }.getOrDefault(false)

    fun saved(c: Context, s: StreamingService): JSONObject? {
        if (guest(c)) return null
        val raw = options(c).getString("last." + s.id, null) ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()?.takeIf { allowed(s, it.optString("url")) }
    }

    fun record(c: Context, s: StreamingService, t: PlaybackTelemetry) {
        if (guest(c) || t.playerActive != true || t.durationSec < 60 || !allowed(s, t.url)) return
        val key = "last." + s.id
        if (t.currentTimeSec >= t.durationSec * 0.9) {
            if (saved(c,s)?.optString("url") == t.url) options(c).edit().remove(key).apply()
        } else if (t.currentTimeSec >= 15) {
            val point = JSONObject().put("url",t.url).put("title",t.title.take(100))
                .put("position",t.currentTimeSec).put("duration",t.durationSec)
            val store = options(c)
            val encoded = point.toString()
            if (encoded != store.getString(key,null)) store.edit().putString(key,encoded).apply()
        }
    }

    fun configure(c: Context, config: JSONObject) {
        val options = options(c)
        for (key in listOf("size","color","background","offset")) {
            config.put(key,options.getInt(key,0))
        }
        if (!guest(c)) config.put("resume",resume)
    }
}

class StallMonitor {
    private var previous = -1L
    private var since = 0L
    private var lastRetry = -120000L
    private var activeSince: Long? = null
    fun tick(now: Long, playing: Boolean, position: Long, frameAge: Long): Boolean {
        if (!playing) activeSince = null
        else if (activeSince == null) activeSince = now
        if (!playing || previous != position) since = now
        previous = position
        if (!playing || now - (activeSince ?: now) < 30000 || now - lastRetry < 120000 || (now - since < 30000 && frameAge < 30000)) return false
        lastRetry = now
        since = now
        return true
    }
}
