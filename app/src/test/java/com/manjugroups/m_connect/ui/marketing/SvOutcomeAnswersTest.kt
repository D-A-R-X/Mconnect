package com.manjugroups.m_connect.ui.marketing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SvOutcomeAnswersTest {

    private val complete = SvOutcomeAnswers.Draft(
        incomeRange = "25k_50k",
        budgetPreferred = "10_20l",
        repaymentMode = "home_loan",
        propertyType = "plot",
        detailedRemarks = "Family will decide after comparing loans.",
    )

    @Test
    fun `follow up needs the four choices and remarks`() {
        assertNull(SvOutcomeAnswers.validate(SvOutcomeAnswers.OUTCOME_FOLLOW_UP, complete))
        assertEquals(
            "Choose the Income Range",
            SvOutcomeAnswers.validate(SvOutcomeAnswers.OUTCOME_FOLLOW_UP, complete.copy(incomeRange = null)),
        )
        assertEquals(
            "Detailed Remarks are required",
            SvOutcomeAnswers.validate(SvOutcomeAnswers.OUTCOME_FOLLOW_UP, complete.copy(detailedRemarks = "  ")),
        )
    }

    @Test
    fun `booking needs a reason and the other text`() {
        assertEquals(
            "Choose at least one Reason for Booking",
            SvOutcomeAnswers.validate(SvOutcomeAnswers.OUTCOME_BOOKING, complete),
        )
        assertEquals(
            "Type the other Reason for Booking",
            SvOutcomeAnswers.validate(SvOutcomeAnswers.OUTCOME_BOOKING, complete.copy(bookingReasons = listOf("other"))),
        )
        val ok = complete.copy(bookingReasons = listOf("location", "other"), bookingReasonOther = "Near school")
        assertNull(SvOutcomeAnswers.validate(SvOutcomeAnswers.OUTCOME_BOOKING, ok))
        val payload = SvOutcomeAnswers.payload(SvOutcomeAnswers.OUTCOME_BOOKING, ok)
        assertEquals(listOf("location", "other"), payload["bookingReasons"])
        assertEquals("Near school", payload["bookingReasonOther"])
        // Follow up never sends booking reasons.
        assertNull(SvOutcomeAnswers.payload(SvOutcomeAnswers.OUTCOME_FOLLOW_UP, ok)["bookingReasons"])
    }
}
