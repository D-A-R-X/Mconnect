package com.manjugroups.m_connect.ui.hr

import org.junit.Assert.*
import org.junit.Test

class PunchFixFreshnessTest {
    private val now = 1_800_000_000_000L
    @Test fun recentCachedFixIsUsableWithoutWaitingForAnotherGpsRequest() {
        assertTrue(PunchFixFreshness.isUsable(12.9, 80.2, now - 2_000, now))
        assertTrue(PunchFixFreshness.isUsable(12.9, 80.2, now - 30_000, now))
    }
    @Test fun staleFutureAndUnknownTimestampCannotBecomeCurrentLocation() {
        assertFalse(PunchFixFreshness.isUsable(12.9, 80.2, now - 30_001, now))
        assertFalse(PunchFixFreshness.isUsable(12.9, 80.2, now + 1_000, now))
        assertFalse(PunchFixFreshness.isUsable(12.9, 80.2, 0, now))
    }
    @Test fun invalidCoordinatesAreRejectedButEitherZeroAxisIsValid() {
        assertFalse(PunchFixFreshness.isUsable(0.0, 0.0, now, now))
        assertFalse(PunchFixFreshness.isUsable(Double.NaN, 80.2, now, now))
        assertFalse(PunchFixFreshness.isUsable(91.0, 80.2, now, now))
        assertFalse(PunchFixFreshness.isUsable(12.9, Double.POSITIVE_INFINITY, now, now))
        assertTrue(PunchFixFreshness.isUsable(0.0, 80.2, now, now))
        assertTrue(PunchFixFreshness.isUsable(12.9, 0.0, now, now))
    }
}
