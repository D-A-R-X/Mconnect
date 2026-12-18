package com.manjugroups.m_connect.ui.telecaller.mywork

import com.manjugroups.m_connect.calls.CallDirection
import com.manjugroups.m_connect.calls.CallManager
import com.manjugroups.m_connect.calls.CallPhase
import com.manjugroups.m_connect.calls.CallSnapshot
import com.manjugroups.m_connect.calls.EndReason
import com.manjugroups.m_connect.calls.LeadCallRequest
import com.manjugroups.m_connect.notifications.DialerEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** My Work keypad Recents: its own store, fed by CallManager transitions (MMS dialer untouched). */
class MyWorkRecentsTest {
    @Before fun reset() = CallManager.resetForTest()
    @After fun after() = CallManager.resetForTest()

    @Test fun rowsDescribeTheEndedCall() {
        val answered = CallSnapshot(sessionId = 1, phase = CallPhase.ENDED, number = "+91 98765 43210", startedAt = 1_000, answeredAt = 3_000, endedAt = 63_000)
        assertEquals(MyWorkRecentCall("9876543210", "outgoing", "Answered", 1_000, 60), MyWorkRecents.row(answered))
        val missed = CallSnapshot(sessionId = 2, phase = CallPhase.ENDED, direction = CallDirection.INCOMING, number = "04445014242", startedAt = 5, endedAt = 9)
        assertEquals(MyWorkRecentCall("04445014242", "incoming", "Missed", 5, 0), MyWorkRecents.row(missed))
        val failed = CallSnapshot(sessionId = 3, phase = CallPhase.ENDED, number = "9876543210", startedAt = 5, endedAt = 9, endReason = EndReason.FAILED)
        assertEquals("Not connected", MyWorkRecents.row(failed)!!.status)
        assertNull(MyWorkRecents.row(CallSnapshot(sessionId = 4, phase = CallPhase.ENDED, number = null)))
        assertNull(MyWorkRecents.row(CallSnapshot(sessionId = 5, phase = CallPhase.ENDED, number = "12ab")))
    }

    @Test fun transitionObserverSeesStartAndEndOfEachCall() {
        val seen = mutableListOf<Pair<CallPhase, CallPhase>>()
        CallManager.transitionObserver = { previous, next -> seen += previous.phase to next.phase }
        CallManager.expect(LeadCallRequest("lead1", "9876543210"), now = 0)
        CallManager.onEvent(DialerEvent("call:ringing-out", mapOf("to" to "9876543210")), 1_000)
        CallManager.onEvent(DialerEvent("call:answered", emptyMap()), 2_000)
        CallManager.onEvent(DialerEvent("call:ended", emptyMap()), 9_000)
        assertEquals(
            listOf(CallPhase.IDLE to CallPhase.DIALING, CallPhase.DIALING to CallPhase.ACTIVE, CallPhase.ACTIVE to CallPhase.ENDED),
            seen,
        )
    }

    @Test fun keypadNumbersMatchTheWebNormalizer() {
        assertEquals("9876543210", DialerNumberInput.parse("+91 98765-43210"))
        assertEquals("04445014242", DialerNumberInput.parse("4445014242"))
        assertNull(DialerNumberInput.parse("98765 4321a"))
        assertNull(DialerNumberInput.parse("98+76543210"))
        assertEquals("18001234567", IndianDialNumber.normalize("18001234567"))
        assertEquals(IndianDialNumber.normalize("044 4501 4242"), IndianDialNumber.normalize(IndianDialNumber.normalize("044 4501 4242")))
    }
}
