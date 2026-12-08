package com.manjugroups.m_connect.ui.lens

import com.manjugroups.m_connect.ui.lens.LensSelfRules.Task
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The full-screen Lens enrollment gate: when it shows, and what it offers. */
class LensGatePolicyTest {

    @Test
    fun serverAnswerIsTheTruth() {
        assertEquals(Task.ENROLL, LensGatePolicy.required(true, Task.ENROLL, false, null, true))
        assertEquals(Task.REENROLL, LensGatePolicy.required(true, Task.REENROLL, false, Task.ENROLL, true))
        // Enrolled (or an admin enrolled the person): the gate lifts even with a stale cache.
        assertNull(LensGatePolicy.required(true, null, false, Task.ENROLL, true))
    }

    @Test
    fun serverAnswerWinsEvenOffline() {
        // The answer already came this launch: keep it (they just lost the network).
        assertEquals(Task.ENROLL, LensGatePolicy.required(true, Task.ENROLL, false, null, false))
        assertNull(LensGatePolicy.required(true, null, false, Task.ENROLL, false))
    }

    @Test
    fun notOnTheServerNeverBlocks() {
        assertNull(LensGatePolicy.required(false, null, true, Task.ENROLL, true))
        assertNull(LensGatePolicy.required(true, Task.ENROLL, true, Task.ENROLL, true))
    }

    @Test
    fun cachedTaskKeepsTheGateUpAcrossReopenWhileOnline() {
        assertEquals(Task.ENROLL, LensGatePolicy.required(false, null, false, Task.ENROLL, true))
        assertEquals(Task.REENROLL, LensGatePolicy.required(false, null, false, Task.REENROLL, true))
        assertNull(LensGatePolicy.required(false, null, false, null, true))
    }

    @Test
    fun offlineAndUnconfirmedNeverBlocks() {
        // Enrolling needs the network, and offline attendance must keep working.
        assertNull(LensGatePolicy.required(false, null, false, Task.ENROLL, false))
        assertNull(LensGatePolicy.required(false, null, false, Task.REENROLL, false))
    }

    @Test
    fun aFailedServerReadNeverBlocksOnTheCachedTask() {
        // Server error (not just offline) before any answer: don't lock staff out.
        assertNull(LensGatePolicy.required(false, null, false, Task.ENROLL, true, readFailed = true))
        // But once the server confirmed the task this launch, it stays.
        assertEquals(Task.ENROLL, LensGatePolicy.required(true, Task.ENROLL, false, null, true, readFailed = true))
    }

    @Test
    fun actionPerTask() {
        assertEquals(LensGatePolicy.Action.FULL_ENROLL, LensGatePolicy.action(Task.ENROLL, false))
        assertEquals(LensGatePolicy.Action.FULL_REPLACE, LensGatePolicy.action(Task.REENROLL, true))
        assertEquals(LensGatePolicy.Action.RETAKE_POSES, LensGatePolicy.action(Task.REENROLL, false))
    }

    @Test
    fun cacheRoundTrip() {
        assertEquals("enroll", LensGatePolicy.encode(Task.ENROLL))
        assertEquals("reenroll", LensGatePolicy.encode(Task.REENROLL))
        assertEquals("", LensGatePolicy.encode(null))
        assertEquals(Task.ENROLL, LensGatePolicy.decode("enroll"))
        assertNull(LensGatePolicy.decode(""))
        assertNull(LensGatePolicy.decode(null))
    }
}
