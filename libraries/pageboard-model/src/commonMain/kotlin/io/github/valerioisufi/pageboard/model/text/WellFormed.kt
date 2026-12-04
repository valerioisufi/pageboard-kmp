package io.github.valerioisufi.pageboard.model.text

import io.github.valerioisufi.pageboard.platform.InternalPageboardApi

/**
 * [text] with every half of a UTF-16 surrogate pair standing alone replaced by U+FFFD; [text]
 * itself when it has none.
 *
 * A text may hold one: the text of a PDF selected between the two halves of a letter outside the
 * BMP (a mathematical letter, an emoji). See `docs/plans/damaged-texts.md`.
 */
@InternalPageboardApi
public fun wellFormed(text: String): String {
    var clean: StringBuilder? = null
    for (i in text.indices) {
        val c = text[i]
        val alone = when {
            c.isHighSurrogate() -> i + 1 == text.length || !text[i + 1].isLowSurrogate()
            c.isLowSurrogate() -> i == 0 || !text[i - 1].isHighSurrogate()
            else -> false
        }
        if (alone) clean = (clean ?: StringBuilder(text.length).append(text, 0, i)).append('�')
        else clean?.append(c)
    }
    return clean?.toString() ?: text
}
