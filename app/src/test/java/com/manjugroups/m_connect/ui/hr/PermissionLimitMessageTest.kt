package com.manjugroups.m_connect.ui.hr

import org.junit.Assert.*
import org.junit.Test

class PermissionLimitMessageTest {
    private fun rejection(used: String, limit: String = "4", announced: String = limit) =
        "Monthly permission limit ($announced hours) exceeded. You have used ${used}h of ${limit}h. Please apply for leave instead."

    @Test fun recurringHoursExplainTheActualRemainingMinutes() {
        assertEquals(
            "This request exceeds your monthly permission limit. Used: 3 hr 5 min of 4 hr. Remaining: 55 min. Choose a shorter duration or apply for leave.",
            PermissionLimitMessage.rewrite(rejection("3.0833333333333333")),
        )
    }

    @Test fun fractionalLimitsAndWholeHoursStayReadable() {
        assertEquals(
            "This request exceeds your monthly permission limit. Used: 30 min of 1 hr 30 min. Remaining: 1 hr. Choose a shorter duration or apply for leave.",
            PermissionLimitMessage.rewrite(rejection("0.5", "1.5")),
        )
        assertTrue(PermissionLimitMessage.rewrite(rejection("2"))!!.contains("Used: 2 hr of 4 hr. Remaining: 2 hr."))
        assertTrue(PermissionLimitMessage.rewrite(rejection("0"))!!.contains("Used: 0 min of 4 hr."))
        assertTrue(PermissionLimitMessage.rewrite(rejection("0.25", "1").replace(" hours)", " hour)"))!!.contains("Used: 15 min of 1 hr. Remaining: 45 min."))
    }

    @Test fun minuteRoundingDoesNotExposeFloatingPointNoiseOrOverstateRemaining() {
        assertTrue(PermissionLimitMessage.rewrite(rejection("0.9999999999999999"))!!.contains("Used: 1 hr of 4 hr. Remaining: 3 hr."))
        assertTrue(PermissionLimitMessage.rewrite(rejection("3.075"))!!.contains("Remaining: 55 min."))
        assertEquals(
            "This request exceeds your monthly permission limit. Used: 4 hr of 4 hr. Remaining: less than 1 min. Please apply for leave instead.",
            PermissionLimitMessage.rewrite(rejection("3.999")),
        )
    }

    @Test fun zeroExhaustedAndOverusedLimitsRemainRefusals() {
        for ((used, limit, displayed) in listOf(Triple("0", "0", "0 min of 0 min"), Triple("4", "4", "4 hr of 4 hr"), Triple("4.5", "4", "4 hr 30 min of 4 hr"))) {
            assertEquals("Monthly permission limit reached. Used: $displayed. Please apply for leave instead.",
                PermissionLimitMessage.rewrite(rejection(used, limit)))
        }
    }

    @Test fun onlyTheKnownConsistentServerTemplateIsRewritten() {
        for (text in listOf("Weekly permission limit exceeded", "Insufficient leave balance", rejection("-1"), rejection("NaN"), rejection("Infinity"), rejection("1e2"), rejection("1", "4", "5"), rejection("100000000000000000000000"), rejection("1") + " Extra instruction")) {
            assertNull(text, PermissionLimitMessage.rewrite(text))
        }
    }

    @Test fun alreadyReadableCopyIsStable() {
        val once = PermissionLimitMessage.rewrite(rejection("3.0833333333333333"))!!
        assertNull(PermissionLimitMessage.rewrite(once))
        assertFalse(once.contains("3.083"))
    }
}
