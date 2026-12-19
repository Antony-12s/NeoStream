package com.neostream.app.engine

enum class BackDecision {
    NAVIGATE_WEB_BACK,
    PROMPT_CONFIRM_EXIT,
    EXIT_TO_HUB
}

/**
 * Smart System Back handler:
 * - If inside a deep web page (not at home), dispatches browser Back.
 * - If at the streaming service home page, requires a second Back press within 1.5s (1500ms)
 *   to return cleanly to the NeoStream Hub.
 */
class SmartBackHandler(
    private val confirmWindowMs: Long = 1_500L,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private var lastHomeBackMs: Long = 0L

    fun onBackPressed(isAtServiceHome: Boolean): BackDecision {
        if (!isAtServiceHome) {
            lastHomeBackMs = 0L
            return BackDecision.NAVIGATE_WEB_BACK
        }
        val now = clockMs()
        return if (lastHomeBackMs > 0L && (now - lastHomeBackMs) <= confirmWindowMs) {
            lastHomeBackMs = 0L
            BackDecision.EXIT_TO_HUB
        } else {
            lastHomeBackMs = now
            BackDecision.PROMPT_CONFIRM_EXIT
        }
    }

    fun reset() {
        lastHomeBackMs = 0L
    }
}
