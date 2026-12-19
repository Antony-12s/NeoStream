package com.neostream.app.ui

import android.content.Context
import android.text.InputType
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.appcompat.widget.AppCompatEditText
import com.neostream.app.engine.ComposingTextDiffer

/**
 * Invisible IME proxy. Never stores text itself; every InputConnection call is translated into
 * minimal X11 edits (BackSpace x N + suffix) via [ComposingTextDiffer], so Samsung Keyboard's
 * composing words (Thai) are never typed twice.
 */
class ImeBridgeEditText @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.appcompat.R.attr.editTextStyle
) : AppCompatEditText(context, attrs, defStyleAttr) {

    interface Sink {
        fun onEdit(backspaces: Int, text: String)
        fun onSpecialKey(name: String)
    }

    var sink: Sink? = null
    private val differ = ComposingTextDiffer()

    private fun emit(edit: ComposingTextDiffer.Edit) {
        if (!edit.isNoop) sink?.onEdit(edit.backspaces, edit.append)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // NO_SUGGESTIONS only: VISIBLE_PASSWORD would hide the Thai keyboard layout.
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN
        differ.reset()

        return object : BaseInputConnection(this, false) {
            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                emit(differ.onSetComposingText(text))
                return true
            }

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                emit(differ.onCommitText(text))
                return true
            }

            override fun finishComposingText(): Boolean {
                differ.onFinishComposingText()
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                val n = beforeLength.coerceAtLeast(0)
                if (n > 0) {
                    repeat(n) { differ.onBackspaceKey() }
                    sink?.onEdit(n, "")
                }
                return true
            }

            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
                deleteSurroundingText(beforeLength, afterLength)

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    when (event.keyCode) {
                        KeyEvent.KEYCODE_DEL -> {
                            differ.onBackspaceKey()
                            sink?.onSpecialKey("Backspace")
                        }
                        KeyEvent.KEYCODE_ENTER -> {
                            differ.reset()
                            sink?.onSpecialKey("Enter")
                        }
                        KeyEvent.KEYCODE_ESCAPE -> sink?.onSpecialKey("Escape")
                        else -> {
                            val c = event.unicodeChar
                            if (c > 0 && !Character.isISOControl(c)) {
                                sink?.onEdit(0, String(Character.toChars(c)))
                            }
                        }
                    }
                }
                return true
            }

            override fun performEditorAction(editorAction: Int): Boolean {
                differ.reset()
                sink?.onSpecialKey("EditorAction")
                return true
            }
        }
    }
}

