package com.neostream.app.model

import androidx.annotation.DrawableRes
import com.neostream.app.R

enum class StreamingService(
    val id: String,
    val displayName: String,
    val shortBadge: String,
    val homeUrl: String,
    val accentColorHex: String,
    val darkSurfaceColorHex: String,
    @DrawableRes val cardDrawableRes: Int,
    val demoFeaturedTitle: String,
    val demoEpisodeSubtitle: String
) {
    NETFLIX(
        id = "netflix",
        displayName = "Netflix",
        shortBadge = "NETFLIX",
        homeUrl = "https://www.netflix.com/browse",
        accentColorHex = "#E50914",
        darkSurfaceColorHex = "#240608",
        cardDrawableRes = R.drawable.logo_card_netflix,
        demoFeaturedTitle = "Stranger Things",
        demoEpisodeSubtitle = "S4 • E7 • The Massacre at Hawkins Lab"
    ),
    DISNEY_PLUS(
        id = "disney_plus",
        displayName = "Disney+",
        shortBadge = "DISNEY+",
        homeUrl = "https://www.disneyplus.com/home",
        accentColorHex = "#11A8B8",
        darkSurfaceColorHex = "#071D33",
        cardDrawableRes = R.drawable.logo_card_disneyplus,
        demoFeaturedTitle = "Shōgun",
        demoEpisodeSubtitle = "S1 • E4 • The Eightfold Fence"
    ),
    HBO_MAX(
        id = "hbo_max",
        displayName = "HBO Max",
        shortBadge = "MAX",
        homeUrl = "https://play.max.com/",
        accentColorHex = "#7B35F5",
        darkSurfaceColorHex = "#1B0B3B",
        cardDrawableRes = R.drawable.logo_card_hbomax,
        demoFeaturedTitle = "House of the Dragon",
        demoEpisodeSubtitle = "S2 • E4 • The Red Dragon and the Gold"
    ),
    PRIME_VIDEO(
        id = "prime_video",
        displayName = "Prime Video",
        shortBadge = "PRIME",
        homeUrl = "https://www.primevideo.com/",
        accentColorHex = "#00A8E1",
        darkSurfaceColorHex = "#06213B",
        cardDrawableRes = R.drawable.logo_card_primevideo,
        demoFeaturedTitle = "Fallout",
        demoEpisodeSubtitle = "S1 • E6 • The Trap"
    );

    companion object {
        fun fromId(id: String?): StreamingService {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: NETFLIX
        }
    }
}
