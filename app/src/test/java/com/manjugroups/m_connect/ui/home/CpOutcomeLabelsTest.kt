package com.manjugroups.m_connect.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CpOutcomeLabelsTest {

    @Test
    fun `SV-fixed CP picker lists Site Visit first, then Booking, Not Interested, Rejected`() {
        assertEquals(
            listOf(
                "Site Visit Confirmed / Rescheduled",
                "Converted as Booking",
                "Client Not Interested / Cancelled",
                "Rejected",
            ),
            svFixedCpOutcomeOptions().map { it.second },
        )
        assertEquals(
            listOf("SITE_VISIT", "BOOKING", "NOT_INTERESTED", "REJECT"),
            svFixedCpOutcomeOptions().map { it.first },
        )
    }

    @Test
    fun `Outcome Completed names the outcome as the picker showed it`() {
        assertEquals("Site Visit Confirmed / Rescheduled", cpOutcomeCompletedLabel("converted_to_site_visit", svFixed = true))
        assertEquals("Site Visit", cpOutcomeCompletedLabel("converted_to_site_visit", svFixed = false))
        assertEquals("Converted as Booking", cpOutcomeCompletedLabel("converted_to_booking", svFixed = true))
        assertEquals("Client Not Interested / Cancelled", cpOutcomeCompletedLabel("not_interested", svFixed = true))
        assertEquals("Client Not Interested", cpOutcomeCompletedLabel("not_interested", svFixed = false))
        assertEquals("Rejected", cpOutcomeCompletedLabel("rejected", svFixed = true))
        assertEquals("Follow-up", cpOutcomeCompletedLabel("postponed", svFixed = false))
        assertEquals("Gift distributed", cpOutcomeCompletedLabel("gift_distributed", svFixed = false))
        assertEquals("Some new outcome", cpOutcomeCompletedLabel("some_new_outcome", svFixed = false))
        assertNull(cpOutcomeCompletedLabel(null, svFixed = false))
        assertNull(cpOutcomeCompletedLabel("  ", svFixed = false))
    }
}
