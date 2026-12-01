package com.manjugroups.m_connect.ui.telecaller.mywork

import java.text.BreakIterator
import java.util.Locale

data class KeypadEditState(val text: String, val selectionStart: Int, val selectionEnd: Int)

/** UI-instance receipt only. Session authority is still checked by the live controller. */
object KeypadInputAdmission {
    fun <T> withCurrentSheet(origin: Any, current: Any?, edit: () -> T): T? =
        if (origin === current) edit() else null
}

/** One pending, owned-window hide; this never changes keyboard settings or session authority. */
class KeypadImeAdmission {
    class Ticket internal constructor(internal val sheet: Any, internal val actor: String, internal val view: Long)
    private var pending: Ticket? = null

    fun request(origin: Any, current: Any?, presentation: EmbeddedKeypadState, actor: String?, showing: Boolean): Ticket? {
        if (origin !== current || !showing || !presentation.ownsView(presentation.viewReceipt(), actor) || actor == null) return null
        val view = presentation.viewReceipt()
        if (pending?.let { it.sheet === origin && it.actor == actor && it.view == view } == true) return null
        return Ticket(origin, actor, view).also { pending = it }
    }

    fun runOwned(ticket: Ticket, current: Any?, presentation: EmbeddedKeypadState, actor: String?, showing: Boolean, hide: () -> Unit): Boolean {
        if (pending !== ticket) return false
        try {
            if (ticket.sheet !== current || !showing || ticket.actor != actor || !presentation.ownsView(ticket.view, actor)) return false
            hide()
            return true
        } finally { if (pending === ticket) pending = null }
    }

    fun retire(origin: Any) { if (pending?.sheet === origin) pending = null }
}

/** Pixel metrics used by the real circular parents and their separate text children. */
object KeypadKeyGeometry {
    data class Metrics(val sidePx: Int, val digitTextPx: Float, val captionTextPx: Float)
    fun metrics(availableWidthPx: Int, density: Float, fontScale: Float): Metrics {
        val scale = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val font = fontScale.takeIf { it.isFinite() && it > 0f } ?: 1f
        val column = (availableWidthPx / 3 - (16f * scale).toInt()).coerceAtLeast(1)
        val desired = (64f * scale * font.coerceAtLeast(1f)).toInt().coerceAtMost((96f * scale).toInt())
        val side = minOf(column, desired).coerceAtLeast(1)
        return Metrics(side, minOf(24f * scale * font, side * .43f), minOf(10f * scale * font, side * .17f))
    }

    /**
     * Full-page keypad, adaptive to the screen: a key is as large as both its
     * column (a third of the width, less a 20dp gap) and its row (a quarter of
     * the keys area, less a 12dp gap) allow, between a 40dp floor and an 88dp
     * cap. Small phones get compact keys that still fit above the Call footer;
     * tall phones get large, easy keys instead of empty space. Digits and
     * letters scale with the key.
     */
    fun metrics(availableWidthPx: Int, availableHeightPx: Int, density: Float, fontScale: Float): Metrics {
        if (availableHeightPx <= 0) return metrics(availableWidthPx, density, fontScale)
        val scale = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val font = (fontScale.takeIf { it.isFinite() && it > 0f } ?: 1f).coerceIn(1f, 1.13f)
        val column = availableWidthPx / 3 - (20f * scale).toInt()
        val row = availableHeightPx / 4 - (12f * scale).toInt()
        val floor = (40f * scale).toInt()
        val cap = (88f * scale).toInt()
        val side = minOf(column, row, cap).coerceAtLeast(minOf(floor, availableWidthPx / 3)).coerceAtLeast(1)
        return Metrics(side, side * .38f * font, side * .15f * font)
    }
}

/** UTF-16 native selection; edits must preserve complete grapheme clusters. No clipboard access. */
object KeypadNumberEdit {
    fun replace(state: KeypadEditState, replacement: String): KeypadEditState {
        val boundaries = characterBoundaries(state.text)
        val (start, end) = selection(state, boundaries)
        val text = state.text.replaceRange(start, end, replacement)
        val caret = start + replacement.length
        return KeypadEditState(text, caret, caret)
    }

    fun backspace(state: KeypadEditState): KeypadEditState {
        val boundaries = characterBoundaries(state.text)
        val (start, end) = selection(state, boundaries)
        if (start != end) return replaceRange(state.text, start, end)
        if (start == 0) return KeypadEditState(state.text, 0, 0)
        val previous = boundaries.last { it < start }
        return replaceRange(state.text, previous, start)
    }

    fun clear(state: KeypadEditState): KeypadEditState =
        KeypadEditState(state.text.take(0), 0, 0)

    private fun replaceRange(text: String, start: Int, end: Int): KeypadEditState =
        KeypadEditState(text.removeRange(start, end), start, start)

    private fun selection(state: KeypadEditState, boundaries: List<Int>): Pair<Int, Int> {
        val first = state.selectionStart.coerceIn(0, state.text.length)
        val second = state.selectionEnd.coerceIn(0, state.text.length)
        val lower = minOf(first, second)
        val upper = maxOf(first, second)
        // Expand even a collapsed caret inside a composed character. Native offsets
        // must never turn a custom-key edit into half a surrogate or combining mark.
        return boundaries.last { it <= lower } to boundaries.first { it >= upper }
    }

    private fun characterBoundaries(text: String): List<Int> {
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(text)
        val result = mutableListOf(0)
        var boundary = iterator.next()
        while (boundary != BreakIterator.DONE) {
            if (boundary == text.length || !joinsAcross(text, boundary)) result += boundary
            boundary = iterator.next()
        }
        return result
    }

    /** Keep newer emoji combinations intact even on older platform/JDK break tables. */
    private fun joinsAcross(text: String, boundary: Int): Boolean {
        if (boundary <= 0 || boundary >= text.length) return false
        if (Character.isHighSurrogate(text[boundary - 1]) && Character.isLowSurrogate(text[boundary])) return true
        val before = text.codePointBefore(boundary)
        val after = text.codePointAt(boundary)
        if (before == 0x0D && after == 0x0A) return true
        if (before == 0x200D || after == 0x200D) return true
        if (isExtender(after)) return true
        if (isRegional(before) && isRegional(after)) {
            var offset = boundary
            var preceding = 0
            while (offset > 0) {
                val codePoint = text.codePointBefore(offset)
                if (!isRegional(codePoint)) break
                preceding++
                offset -= Character.charCount(codePoint)
            }
            return preceding % 2 == 1
        }
        return false
    }

    private fun isRegional(value: Int) = value in 0x1F1E6..0x1F1FF

    private fun isExtender(value: Int): Boolean {
        val kind = Character.getType(value)
        return kind == Character.NON_SPACING_MARK.toInt() ||
            kind == Character.COMBINING_SPACING_MARK.toInt() ||
            kind == Character.ENCLOSING_MARK.toInt() ||
            value in 0xFE00..0xFE0F || value in 0xE0100..0xE01EF ||
            value in 0x1F3FB..0x1F3FF || value in 0xE0020..0xE007F
    }
}
