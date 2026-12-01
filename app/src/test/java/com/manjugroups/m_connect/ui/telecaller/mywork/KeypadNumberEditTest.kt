package com.manjugroups.m_connect.ui.telecaller.mywork

import org.junit.Assert.*
import org.junit.Test

class KeypadNumberEditTest {
    @Test fun imeHideUsesTheActualOwnedPresentationAndNeverAnOldSheetOrActor() {
        val state = EmbeddedKeypadState().apply { becomeVisible("actor-a"); request(EmbeddedKeypadState.Modal.KEYPAD) }
        val admission = KeypadImeAdmission(); val sheet = Any(); var hides = 0
        assertNull(admission.request(Any(), sheet, state, "actor-a", true))
        assertNull(admission.request(sheet, sheet, state, "actor-b", true))
        assertNull(admission.request(sheet, sheet, state, "actor-a", false))
        val first = admission.request(sheet, sheet, state, "actor-a", true)!!
        assertNull(admission.request(sheet, sheet, state, "actor-a", true))
        state.becomeVisible("actor-b")
        assertFalse(admission.runOwned(first, sheet, state, "actor-b", true) { hides++ })
        val renewed = admission.request(sheet, sheet, state, "actor-b", true)!!
        assertTrue(admission.runOwned(renewed, sheet, state, "actor-b", true) { hides++ })
        assertEquals(1, hides)
    }

    @Test fun anOldImeCallbackCannotReleaseTheNewSheetsPendingTicket() {
        val state = EmbeddedKeypadState().apply { becomeVisible("actor"); request(EmbeddedKeypadState.Modal.KEYPAD) }
        val admission = KeypadImeAdmission(); val a = Any(); val b = Any(); var hides = 0
        val old = admission.request(a, a, state, "actor", true)!!
        val current = admission.request(b, b, state, "actor", true)!!
        assertFalse(admission.runOwned(old, b, state, "actor", true) { hides++ })
        admission.retire(a)
        assertNull(admission.request(b, b, state, "actor", true))
        assertTrue(admission.runOwned(current, b, state, "actor", true) { hides++ })
        assertEquals(1, hides)
    }

    @Test fun hiddenOrDismissedImeCallbacksNeverHideAnotherWindowsInput() {
        val state = EmbeddedKeypadState().apply { becomeVisible("actor"); request(EmbeddedKeypadState.Modal.KEYPAD) }
        val admission = KeypadImeAdmission(); val sheet = Any(); var hides = 0
        val ticket = admission.request(sheet, sheet, state, "actor", true)!!
        state.hostVisible = false
        assertFalse(admission.runOwned(ticket, sheet, state, "actor", true) { hides++ })
        state.becomeVisible("actor")
        val next = admission.request(sheet, sheet, state, "actor", true)!!
        admission.retire(sheet)
        assertFalse(admission.runOwned(next, sheet, state, "actor", true) { hides++ })
        assertEquals(0, hides)
    }

    @Test fun circularKeyGeometryFitsNarrowAndLargeFontColumnsWithoutTextOverflow() {
        for (density in listOf(1f, 2.75f)) for (widthDp in listOf(240, 320, 400)) for (fontScale in listOf(1f, 1.5f, 2.5f)) {
            val width = (widthDp * density).toInt()
            val key = KeypadKeyGeometry.metrics(width, density, fontScale)
            assertTrue(key.sidePx > 0)
            assertTrue(key.sidePx * 3 <= width)
            assertTrue(key.sidePx <= (96 * density).toInt())
            assertTrue(key.digitTextPx <= key.sidePx * .43f)
            assertTrue(key.captionTextPx <= key.sidePx * .17f)
            assertTrue(key.digitTextPx + key.captionTextPx < key.sidePx)
        }
        assertTrue(KeypadKeyGeometry.metrics(360, 1f, 2f).sidePx > KeypadKeyGeometry.metrics(360, 1f, 1f).sidePx)
    }

    @Test fun fullPageKeysAdaptToWidthAndHeight() {
        for (density in listOf(1f, 2.625f, 3.5f)) for (widthDp in listOf(300, 360, 411, 600))
            for (heightDp in listOf(232, 300, 420, 560, 800)) for (fontScale in listOf(0.85f, 1f, 1.3f, 2f)) {
                val width = (widthDp * density).toInt()
                val height = (heightDp * density).toInt()
                val key = KeypadKeyGeometry.metrics(width, height, density, fontScale)
                val case = "w=$widthDp h=$heightDp d=$density f=$fontScale"
                // Three keys and their gaps fit the width; four rows and their gaps fit the height.
                assertTrue(case, (key.sidePx + (20 * density).toInt()) * 3 <= width)
                assertTrue(case, (key.sidePx + (12 * density).toInt()) * 4 <= height)
                assertTrue(case, key.sidePx >= (40 * density).toInt())
                assertTrue(case, key.sidePx <= (88 * density).toInt())
                assertTrue(case, key.digitTextPx <= key.sidePx * .43f)
                assertTrue(case, key.captionTextPx <= key.sidePx * .17f)
                assertTrue(case, key.digitTextPx + key.captionTextPx < key.sidePx)
            }
        // Roomy phones get the large 88dp key instead of empty space; short ones shrink to fit.
        assertEquals((88 * 2.625f).toInt(), KeypadKeyGeometry.metrics((379 * 2.625f).toInt(), (540 * 2.625f).toInt(), 2.625f, 1f).sidePx)
        assertTrue(KeypadKeyGeometry.metrics(1000, 600, 2.625f, 1f).sidePx < KeypadKeyGeometry.metrics(1000, 1400, 2.625f, 1f).sidePx)
        // Unknown height falls back to the width-based size.
        assertEquals(KeypadKeyGeometry.metrics(1080, 2.75f, 1f), KeypadKeyGeometry.metrics(1080, 0, 2.75f, 1f))
    }

    @Test fun retiredSheetEventsCannotTouchTheCurrentSheetsDraft() {
        val oldSheet = Any()
        val currentSheet = Any()
        var edits = 0
        var draft = KeypadEditState("1234", 2, 2)
        for (edit in listOf<(KeypadEditState) -> KeypadEditState>(
            { KeypadNumberEdit.replace(it, "9") }, KeypadNumberEdit::backspace, KeypadNumberEdit::clear,
        )) {
            KeypadInputAdmission.withCurrentSheet(oldSheet, currentSheet) { edits++; draft = edit(draft) }
        }
        assertEquals(0, edits)
        assertEquals(KeypadEditState("1234", 2, 2), draft)
        KeypadInputAdmission.withCurrentSheet(currentSheet, null) { edits++ }
        assertEquals(0, edits)
    }
    @Test fun theSameSheetCanStillEditWithItsCurrentRenewedSessionReceipt() {
        val sheet = Any()
        val state = EmbeddedKeypadState()
        state.becomeVisible("original")
        state.request(EmbeddedKeypadState.Modal.KEYPAD)
        state.becomeVisible("renewed")
        var draft = KeypadEditState("1234", 2, 2)
        var edits = 0
        KeypadInputAdmission.withCurrentSheet(sheet, sheet) {
            if (state.ownsView(state.viewReceipt(), "renewed")) {
                edits++; draft = KeypadNumberEdit.replace(draft, "9")
            }
        }
        assertEquals(1, edits)
        assertEquals(KeypadEditState("12934", 3, 3), draft)
    }
    @Test fun insertionAndNativePasteReplaceTheSelectionAndKeepCaret() {
        assertEquals(KeypadEditState("1234", 3, 3), KeypadNumberEdit.replace(KeypadEditState("124", 2, 2), "3"))
        assertEquals(KeypadEditState("12+91 5634", 8, 8), KeypadNumberEdit.replace(KeypadEditState("1234", 2, 2), "+91 56"))
        assertEquals(KeypadEditState("1934", 2, 2), KeypadNumberEdit.replace(KeypadEditState("1234", 1, 2), "9"))
        assertEquals(KeypadEditState("194", 2, 2), KeypadNumberEdit.replace(KeypadEditState("1234", 3, 1), "9"))
    }
    @Test fun editsClampInvalidNativeOffsetsWithoutChangingNumberValidation() {
        assertEquals(KeypadEditState("9", 1, 1), KeypadNumberEdit.replace(KeypadEditState("1234", -8, 99), "9"))
        assertEquals(KeypadEditState("+91 (12)", 8, 8), KeypadNumberEdit.replace(KeypadEditState("", 0, 0), "+91 (12)"))
        assertEquals(KeypadEditState("", 0, 0), KeypadNumberEdit.clear(KeypadEditState("1234", 2, 2)))
    }
    @Test fun backspaceRemovesSelectedTextOrOneWholePrecedingGrapheme() {
        assertEquals(KeypadEditState("14", 1, 1), KeypadNumberEdit.backspace(KeypadEditState("1234", 1, 3)))
        assertEquals(KeypadEditState("134", 1, 1), KeypadNumberEdit.backspace(KeypadEditState("1234", 2, 2)))
        assertEquals(KeypadEditState("1234", 0, 0), KeypadNumberEdit.backspace(KeypadEditState("1234", 0, 0)))
        for (cluster in listOf("😀", "e\u0301", "👩‍👩‍👧‍👦", "👍🏽", "🇮🇳", "✈️", "\r\n")) {
            assertEquals(cluster, KeypadEditState("12", 1, 1),
                KeypadNumberEdit.backspace(KeypadEditState("1${cluster}2", 1 + cluster.length, 1 + cluster.length)))
        }
    }
    @Test fun aSelectionInsideComposedTextExpandsRatherThanSplittingIt() {
        assertEquals(KeypadEditState("192", 2, 2), KeypadNumberEdit.replace(KeypadEditState("1😀2", 2, 2), "9"))
        assertEquals(KeypadEditState("192", 2, 2), KeypadNumberEdit.replace(KeypadEditState("1e\u03012", 2, 3), "9"))
    }
    @Test fun regionalPairsAreSeparateAndEmptyEditsStayLocal() {
        val text = "1🇮🇳🇬🇧2"
        assertEquals(KeypadEditState("1🇮🇳2", 5, 5),
            KeypadNumberEdit.backspace(KeypadEditState(text, 9, 9)))
        assertEquals(KeypadEditState("", 0, 0), KeypadNumberEdit.backspace(KeypadEditState("", 0, 0)))
        assertEquals(KeypadEditState("123", 1, 1), KeypadNumberEdit.replace(KeypadEditState("123", 1, 1), ""))
    }
}
