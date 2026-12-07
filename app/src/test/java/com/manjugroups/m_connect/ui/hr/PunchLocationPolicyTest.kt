package com.manjugroups.m_connect.ui.hr

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PunchLocationPolicyTest {
    private val now = 1_800_000_000_000L

    private data class Fix(val lat: Double, val lng: Double, val time: Long)

    private val office = Fix(12.9, 80.2, now - 5_000)
    private val homeLastNight = Fix(13.0, 80.1, now - 12 * 3_600_000L)

    private fun usable(fix: Fix) = PunchFixFreshness.isUsable(fix.lat, fix.lng, fix.time, now)

    private class Gps(val lastKnown: List<Fix?>, val fresh: List<Fix?>) {
        val waits = mutableListOf<Long>()
        private var lastKnownReads = 0
        suspend fun recent(): Fix? = lastKnown.getOrNull(lastKnownReads++) ?: lastKnown.lastOrNull()
        suspend fun fresh(timeoutMs: Long): Fix? {
            waits += timeoutMs
            return fresh.getOrNull(waits.size - 1)
        }
    }

    private fun pick(gps: Gps, attempts: List<Long> = listOf(6_000L)) = runBlocking {
        PunchLocationPolicy.pick(attempts, gps::recent, gps::fresh, ::usable)
    }

    @Test fun aFixFromTheLast30SecondsIsUsedWithoutWaitingForGps() {
        val gps = Gps(lastKnown = listOf(office), fresh = listOf(Fix(1.0, 1.0, now)))
        assertEquals(office, pick(gps))
        assertEquals(emptyList<Long>(), gps.waits)
    }

    @Test fun anOldLastKnownFixIsNeverSentAsTheCurrentLocation() {
        // Indoors, GPS gives nothing in 6 s. It used to send last night's fix.
        val gps = Gps(lastKnown = listOf(homeLastNight), fresh = listOf(null))
        assertNull(pick(gps))
        assertEquals(listOf(6_000L), gps.waits)
    }

    @Test fun withAnOldLastKnownFixTheAppWaitsForAFreshOne() {
        val fresh = Fix(12.91, 80.21, now - 1_000)
        val gps = Gps(lastKnown = listOf(homeLastNight), fresh = listOf(fresh))
        assertEquals(fresh, pick(gps))
    }

    @Test fun aFixTheDeviceGotDuringTheWaitStillCounts() {
        val gps = Gps(lastKnown = listOf(null, office), fresh = listOf(null))
        assertEquals(office, pick(gps))
    }

    @Test fun eachAttemptHasItsOwnTimeLimit() {
        val fresh = Fix(12.91, 80.21, now)
        val gps = Gps(lastKnown = listOf(null), fresh = listOf(null, fresh))
        assertEquals(fresh, pick(gps, listOf(6_000L, 10_000L)))
        assertEquals(listOf(6_000L, 10_000L), gps.waits)
    }

    @Test fun aZeroZeroFixIsIgnored() {
        val gps = Gps(lastKnown = listOf(Fix(0.0, 0.0, now)), fresh = listOf(Fix(0.0, 0.0, now)))
        assertNull(pick(gps))
    }
}
