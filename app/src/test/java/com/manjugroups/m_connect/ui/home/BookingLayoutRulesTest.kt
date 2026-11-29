package com.manjugroups.m_connect.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookingLayoutRulesTest {
    @Test
    fun propertyTypeMatchesTheWebForm() {
        assertEquals("Plot", BookingLayoutRules.propertyType("plot"))
        assertEquals("Plot", BookingLayoutRules.propertyType(" Plots_Only "))
        assertEquals("Apartment", BookingLayoutRules.propertyType("flat"))
        assertEquals("Villa", BookingLayoutRules.propertyType("Villa"))
        assertEquals("Commercial", BookingLayoutRules.propertyType("commercial"))
        assertNull(BookingLayoutRules.propertyType("corner"))
        assertNull(BookingLayoutRules.propertyType(null))
    }

    @Test
    fun bookingDateWindowMatchesTheServer() {
        val today = "2026-11-29"
        val oldest = "2026-11-22"
        assertNull(BookingLayoutRules.bookingDateError("2026-11-29", today, oldest))
        assertNull(BookingLayoutRules.bookingDateError("2026-11-22", today, oldest))
        assertEquals(
            "Booking date cannot be in the future",
            BookingLayoutRules.bookingDateError("2026-11-30", today, oldest),
        )
        assertEquals(
            "Booking date can only be today or within the last 7 days",
            BookingLayoutRules.bookingDateError("2026-11-21", today, oldest),
        )
        // Super admin: any earlier date, never a future one.
        assertNull(BookingLayoutRules.bookingDateError("2026-01-01", today, null))
        assertEquals(
            "Booking date cannot be in the future",
            BookingLayoutRules.bookingDateError("2026-12-01", today, null),
        )
    }

    @Test
    fun mapBookingsKeepTheirOwnDraftPerPlot() {
        assertEquals("standalone:s1", BookingDraftManager.buildSourceKey(null, null, "s1"))
        assertEquals(
            "standalone:s1:plot:u25",
            BookingDraftManager.buildSourceKey(null, null, "s1", standalonePlotId = "u25"),
        )
        // CP / SV drafts are unchanged even if a plot id is passed.
        assertEquals("sv:v1", BookingDraftManager.buildSourceKey(null, "v1", "s1", standalonePlotId = "u25"))
        assertEquals("cp:c1", BookingDraftManager.buildSourceKey("c1", null, "s1", standalonePlotId = "u25"))
    }
}
