package com.neostream.app.engine

/**
 * Composing-Text Diffing for IMEs (Samsung Keyboard / Thai) that accumulate a whole word via
 * `setComposingText()` instead of committing characters one by one.
 *
 * Only the minimal edit (BackSpace count + appended suffix) is forwarded to X11, so
 * "ท" -> "ทห" -> "ทหม" -> commit("ทหม") yields exactly "ทหม" instead of "ททหทหม".
 * All comparisons are done on Unicode code points (Thai vowels / tone marks are separate code points).
 */
class ComposingTextDiffer {

    data class Edit(val backspaces: Int, val append: String) {
        val isNoop: Boolean get() = backspaces == 0 && append.isEmpty()
    }

    var lastComposingText: String = ""
        private set

    fun onSetComposingText(text: CharSequence?): Edit {
        val next = text?.toString().orEmpty()
        val edit = diff(lastComposingText, next)
        lastComposingText = next
        return edit
    }

    fun onCommitText(text: CharSequence?): Edit {
        val next = text?.toString().orEmpty()
        val edit = diff(lastComposingText, next)
        lastComposingText = ""
        return edit
    }

    /** finishComposingText(): just forget; never re-send text. */
    fun onFinishComposingText() {
        lastComposingText = ""
    }

    /** Hardware/soft DEL arriving while a composition is displayed: drop its last code point. */
    fun onBackspaceKey(): Boolean {
        if (lastComposingText.isEmpty()) return false
        val cps = lastComposingText.codePointCount(0, lastComposingText.length)
        lastComposingText = lastComposingText.substring(0, lastComposingText.offsetByCodePoints(0, cps - 1))
        return true
    }

    fun reset() {
        lastComposingText = ""
    }

    companion object {
        fun diff(previous: String, next: String): Edit {
            val prev = previous.codePoints().toArray()
            val nxt = next.codePoints().toArray()
            var common = 0
            val limit = minOf(prev.size, nxt.size)
            while (common < limit && prev[common] == nxt[common]) common++
            val backspaces = prev.size - common
            val append = StringBuilder()
            for (i in common until nxt.size) append.appendCodePoint(nxt[i])
            return Edit(backspaces, append.toString())
        }
    }
}
