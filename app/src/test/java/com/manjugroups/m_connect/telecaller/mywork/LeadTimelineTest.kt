package com.manjugroups.m_connect.telecaller.mywork

import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LeadTimelineTest {

    @Test fun parsesTheTimeline() {
        val json = """
            {"mainLead":{"_id":"L1","coreLeadId":"u1","leadCode":"C1","contactName":"Test","mobileNumber":"9000000000",
               "source":"facebook","temperature":"warm","followUpRemarks":"Call after lunch",
               "assignedStaff":{"name":"Agent"},"manualProfile":{"organizationName":"Clinic","organizationType":"clinic"}},
             "aggregatedProfile":{"interestedProduct":"Plan A"},
             "calls":[
               {"callId":"k1","callAt":1764131400000,"status":"ANSWERED","callType":"OUTBOUND","duration":"95","talkTime":"80",
                "analysis":{"summary":"Wants a demo","leadDecision":{"action":"FOLLOW_UP"},"status":"completed"},
                "callEntryStatus":"agent_review"},
               {"callId":"k2","status":"no_answer","asterCallStatus":"NOT_ANSWERED","duration":"00:00:35"}
             ],
             "totalCalls":7}
        """.trimIndent()
        val t = LeadTimelineParser.parse(JsonParser.parseString(json))!!
        assertEquals("L1", t.lead.id)
        assertEquals("Agent", t.lead.assignedToStaffName)
        assertEquals("Clinic", t.lead.organizationName)
        assertEquals("Plan A", t.lead.interestedProduct)
        assertEquals(7, t.totalCalls)
        assertEquals("Wants a demo", t.latestAnalysed?.summary)
        assertEquals("FOLLOW_UP", t.calls[0].aiAction)
        assertEquals(35, t.calls[1].durationSec)
    }

    @Test fun nullTimelineIsNotFound() {
        assertNull(LeadTimelineParser.parse(null))
        assertNull(LeadTimelineParser.parse(JsonParser.parseString("{}")))
    }

    @Test fun talkVersusRingTime() {
        val answered = TimelineCall(callId = "a", status = "ANSWERED", talkTimeSec = 80, durationSec = 95)
        assertTrue(CallTalkTime.isAnswered(answered))
        assertEquals("1:20", CallTalkTime.label(answered))
        val rang = TimelineCall(callId = "b", status = "no_answer", durationSec = 35)
        assertFalse(CallTalkTime.isAnswered(rang))
        assertEquals("0:35 ring", CallTalkTime.label(rang))
        assertEquals("No answer", CallTalkTime.statusLabel(rang))
        val byAster = TimelineCall(callId = "c", status = null, asterCallStatus = "ANSWERED", durationSec = 60)
        assertEquals("1:00", CallTalkTime.label(byAster))
        assertNull(CallTalkTime.label(TimelineCall(callId = "d")))
        assertEquals("Abandoned", CallTalkTime.statusLabel(TimelineCall(callId = "e", status = "abandoned")))
    }

    @Test fun parsesDurationShapes() {
        assertEquals(35, CallTalkTime.parseSeconds(JsonPrimitive(35)))
        assertEquals(35, CallTalkTime.parseSeconds(JsonPrimitive("35")))
        assertEquals(35, CallTalkTime.parseSeconds(JsonPrimitive("00:00:35")))
        assertEquals(65, CallTalkTime.parseSeconds(JsonPrimitive("1m 5s")))
        assertNull(CallTalkTime.parseSeconds(JsonPrimitive("n/a")))
    }
}
