package com.neostream.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposingTextDifferTest {

    /** Minimal X11 text-field simulator: BackSpace removes one code point, text appends. */
    private class Field {
        val sb = StringBuilder()
        fun apply(e: ComposingTextDiffer.Edit) {
            repeat(e.backspaces) {
                if (sb.isNotEmpty()) sb.setLength(sb.offsetByCodePoints(sb.length, -1))
            }
            sb.append(e.append)
        }
        override fun toString() = sb.toString()
    }

    @Test
    fun thaiComposingSequenceDoesNotDouble() {
        val d = ComposingTextDiffer()
        val f = Field()
        f.apply(d.onSetComposingText("ท"))
        assertEquals("ท", f.toString())
        f.apply(d.onSetComposingText("ทห"))
        assertEquals("ทห", f.toString())
        f.apply(d.onSetComposingText("ทหม"))
        assertEquals("ทหม", f.toString())
        // commit of the already displayed word must be a no-op
        val commit = d.onCommitText("ทหม")
        assertTrue(commit.isNoop)
        f.apply(commit)
        assertEquals("ทหม", f.toString())
        assertEquals("", d.lastComposingText)
    }

    @Test
    fun setComposingSendsOnlyCommonPrefixDiff() {
        val d = ComposingTextDiffer()
        assertEquals(ComposingTextDiffer.Edit(0, "ท"), d.onSetComposingText("ท"))
        assertEquals(ComposingTextDiffer.Edit(0, "ห"), d.onSetComposingText("ทห"))
        // replacement of last char: 1 backspace + new char
        assertEquals(ComposingTextDiffer.Edit(1, "ก"), d.onSetComposingText("ทก"))
        // deletion
        assertEquals(ComposingTextDiffer.Edit(1, ""), d.onSetComposingText("ท"))
    }

    @Test
    fun thaiVowelsAndToneMarksAreCodePointsAndTypedOnce() {
        val d = ComposingTextDiffer()
        val f = Field()
        val word = "ก\u0E31\u0E19\u0E39\u0E48\u0E4A\u0E47\u0E4C\u0E34\u0E35\u0E36\u0E37\u0E38\u0E4B" // ก ั น ู ่ ๊ ็ ์ ิ ี ึ ื ุ ๋
        var typed = ""
        for (cp in word.codePoints().toArray()) {
            typed += String(Character.toChars(cp))
            f.apply(d.onSetComposingText(typed))
        }
        assertEquals(word, f.toString())
        f.apply(d.onCommitText(word))
        assertEquals(word, f.toString())
    }

    @Test
    fun commitWithTrailingSpaceAppendsOnlySpace() {
        val d = ComposingTextDiffer()
        val f = Field()
        f.apply(d.onSetComposingText("สวัสดี"))
        f.apply(d.onCommitText("สวัสดี "))
        assertEquals("สวัสดี ", f.toString())
    }

    @Test
    fun commitWithoutComposingSendsWholeText() {
        val d = ComposingTextDiffer()
        assertEquals(ComposingTextDiffer.Edit(0, "ไทย"), d.onCommitText("ไทย"))
    }

    @Test
    fun finishComposingOnlyClearsStateAndNeverResends() {
        val d = ComposingTextDiffer()
        val f = Field()
        f.apply(d.onSetComposingText("ทห"))
        d.onFinishComposingText()
        assertEquals("", d.lastComposingText)
        assertEquals("ทห", f.toString())
        // a fresh composition after finish starts from scratch (no extra backspaces)
        assertEquals(ComposingTextDiffer.Edit(0, "ม"), d.onSetComposingText("ม"))
    }

    @Test
    fun backspaceWhileComposingDropsLastCodePoint() {
        val d = ComposingTextDiffer()
        d.onSetComposingText("ทหม")
        assertTrue(d.onBackspaceKey())
        assertEquals("ทห", d.lastComposingText)
        d.reset()
        assertFalse(d.onBackspaceKey())
    }

    @Test
    fun emojiSurrogatePairsCountAsOneCodePoint() {
        val e = ComposingTextDiffer.diff("a\uD83D\uDE00", "a")
        assertEquals(1, e.backspaces)
        assertEquals("", e.append)
    }
}
