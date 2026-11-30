package com.manjugroups.m_connect.calls

import com.manjugroups.m_connect.notifications.DialerEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** My Work's view of MMS dialer calls (WebView bridge events -> CallManager). */
class MmsLeadCallsTest {

    @Before fun reset() = CallManager.resetForTest()
    @After fun after() = CallManager.resetForTest()

    private fun event(type: String, vararg payload: Pair<String, Any>) = DialerEvent(type, mapOf(*payload))

    @Test
    fun answeredCallFromMyWorkEndsWithItsLead() {
        CallManager.expect(LeadCallRequest("lead1", "+91 98765 43210", "Ravi"), now = 1_000)
        CallManager.onEvent(event("call:ringing-out", "to" to "9876543210"), 2_000)
        assertEquals(CallPhase.DIALING, CallManager.state.value.phase)
        assertEquals("lead1", CallManager.state.value.leadId)
        assertEquals("Ravi", CallManager.state.value.title)
        CallManager.onEvent(event("call:answered"), 5_000)
        CallManager.onEvent(event("call:ended"), 65_000)
        val s = CallManager.state.value
        assertEquals(CallPhase.ENDED, s.phase)
        assertEquals(5_000L, s.answeredAt)
        assertEquals(CallDirection.OUTGOING, s.direction)
        assertEquals(1L, s.seq)
    }

    @Test
    fun unansweredCallEndsFailedWithoutAnsweredAt() {
        CallManager.expect(LeadCallRequest("lead1", "9876543210"), now = 0)
        CallManager.onEvent(event("call:ringing-out", "to" to "9876543210"), 1_000)
        CallManager.onEvent(event("call:progress", "status" to "busy"), 3_000)
        val s = CallManager.state.value
        assertEquals(CallPhase.ENDED, s.phase)
        assertNull(s.answeredAt)
        assertTrue(s.failed)
    }

    @Test
    fun aCallToAnotherNumberIsNotLabelledWithTheRow() {
        CallManager.expect(LeadCallRequest("lead1", "9876543210"), now = 0)
        CallManager.onEvent(event("call:ringing-out", "to" to "9000000001"), 1_000)
        assertNull(CallManager.state.value.leadId)
    }

    @Test
    fun aStaleRequestDoesNotLabelALaterCall() {
        CallManager.expect(LeadCallRequest("lead1", "9876543210"), now = 0)
        CallManager.onEvent(event("call:ringing-out", "to" to "9876543210"), 11 * 60_000L)
        assertNull(CallManager.state.value.leadId)
    }

    @Test
    fun eachCallGetsANewSeqAndIncomingCallsCarryNoLead() {
        CallManager.onEvent(event("call:incoming", "from" to "9000000002"), 1_000)
        assertEquals(CallDirection.INCOMING, CallManager.state.value.direction)
        assertNull(CallManager.state.value.leadId)
        CallManager.onEvent(event("call:ended"), 2_000)
        CallManager.onEvent(event("call:ringing-out", "to" to "9000000003"), 3_000)
        assertEquals(2L, CallManager.state.value.seq)
        // Events for a finished call don't reopen it.
        CallManager.onEvent(event("call:ended"), 4_000)
        CallManager.onEvent(event("call:ended"), 5_000)
        assertEquals(CallPhase.ENDED, CallManager.state.value.phase)
        assertEquals(2L, CallManager.state.value.seq)
    }
}
