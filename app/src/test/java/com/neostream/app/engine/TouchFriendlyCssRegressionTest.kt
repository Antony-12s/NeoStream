package com.neostream.app.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TouchFriendlyCssRegressionTest {

    @Test
    fun touchFriendlyCssExcludesTimelineAndScrubberElementsFromBlockingOverrides() {
        val cssFile = listOf(
            File("src/main/assets/extensions/neostream-enhancer/touch_friendly.css"),
            File("app/src/main/assets/extensions/neostream-enhancer/touch_friendly.css")
        ).firstOrNull { it.exists() }
            ?: error("touch_friendly.css not found in assets/extensions/neostream-enhancer/")

        val css = cssFile.readText()

        // Must explicitly exclude sliders, scrubbers, timelines, and progress elements from button resizing
        assertTrue(css.contains(":not([role=\"slider\"])"))
        assertTrue(css.contains(":not([class*=\"scrubber\"])"))
        assertTrue(css.contains(":not([class*=\"timeline\"])"))
        assertTrue(css.contains(":not([class*=\"progress\"])"))

        // Must preserve direct horizontal drag on timelines/scrubbers
        assertTrue(css.contains("pointer-events: auto !important"))
        assertTrue(css.contains("touch-action: pan-x !important"))

        // Regression guard: must NEVER disable pointer events on player controls
        assertFalse(css.contains("pointer-events: none"))
    }
}
