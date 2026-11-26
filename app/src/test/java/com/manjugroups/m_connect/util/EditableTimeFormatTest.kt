package com.manjugroups.m_connect.util

import org.junit.Assert.assertEquals
import org.junit.Test

class EditableTimeFormatTest {

    @Test
    fun `PM display text is stored as 24-hour time`() {
        assertEquals("13:00", EditableTimeFormat.toStorage("01:00 PM"))
        assertEquals("12:30", EditableTimeFormat.toStorage("12:30 PM"))
        assertEquals("23:45", EditableTimeFormat.toStorage("11:45 pm"))
        assertEquals("13:05", EditableTimeFormat.toStorage("1:05 PM"))
        assertEquals("13:00", EditableTimeFormat.toStorage("01:00PM"))
    }

    @Test
    fun `AM display text and storage values stay as they are`() {
        assertEquals("01:00", EditableTimeFormat.toStorage("01:00 AM"))
        assertEquals("00:15", EditableTimeFormat.toStorage("12:15 AM"))
        assertEquals("13:00", EditableTimeFormat.toStorage("13:00"))
        assertEquals("09:30", EditableTimeFormat.toStorage("9:30"))
        assertEquals("13:00", EditableTimeFormat.toStorage("13:00:00"))
        assertEquals("13:00", EditableTimeFormat.toStorage("2026-11-26T13:00:00"))
    }

    @Test
    fun `storage values display in 12-hour form`() {
        assertEquals("01:00 PM", EditableTimeFormat.toDisplay("13:00"))
        assertEquals("12:30 PM", EditableTimeFormat.toDisplay("12:30"))
        assertEquals("01:00 PM", EditableTimeFormat.toDisplay("01:00 PM"))
    }

    @Test
    fun `blank and unreadable values pass through`() {
        assertEquals("", EditableTimeFormat.toStorage("  "))
        assertEquals("soon", EditableTimeFormat.toStorage("soon"))
    }
}
