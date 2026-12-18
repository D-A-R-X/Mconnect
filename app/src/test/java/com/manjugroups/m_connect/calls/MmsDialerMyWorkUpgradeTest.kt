package com.manjugroups.m_connect.calls

import com.google.gson.JsonParser
import com.manjugroups.m_connect.telecaller.mywork.MyWorkFormat
import com.manjugroups.m_connect.telecaller.mywork.WorkFilters
import com.manjugroups.m_connect.telecaller.review.CallDetailParser
import com.manjugroups.m_connect.telecaller.review.RecordingUrl
import com.manjugroups.m_connect.telecaller.review.TranscriptData
import com.manjugroups.m_connect.telecaller.review.TranscriptSpeakers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MmsDialerMyWorkUpgradeTest {

    @Test
    fun missionRequestCountsOnlyIncludedOnlyWhenRequested() {
        val normal = MyWorkFormat.missionRequest(WorkFilters(), page = 1, nowMs = 1_700_000_000_000L)
        assertFalse(normal.containsKey("countsOnly"))

        val countsOnly = MyWorkFormat.missionRequest(WorkFilters(), page = 1, nowMs = 1_700_000_000_000L, countsOnly = true)
        assertEquals(true, countsOnly["countsOnly"])
    }

    @Test
    fun dialerCallTargetParserExtractsDestinationAndIds() {
        val json = JsonParser.parseString(
            """{"leadId":"ld1","coreLeadId":"core1","leadCode":"LD-101","contactName":"Ravi","destination":"+91 98765 43210","displayLabel":"Ravi"}""",
        )
        val target = DialerCallTargetParser.parse(json)
        assertNotNull(target)
        assertEquals("ld1", target!!.leadId)
        assertEquals("core1", target.coreLeadId)
        assertEquals("919876543210", target.destination)
        assertEquals("Ravi", target.contactName)

        assertNull(DialerCallTargetParser.parse(JsonParser.parseString("""{"destination":"123"}""")))
    }

    @Test
    fun callStateMachineTransitionsOutgoingAndPreventsDoubleOutcomePrompt() {
        var s = CallSnapshot()
        s = CallStateMachine.reduce(s, CallInput.OutgoingPrepare("9876543210", "Ravi", CallPurpose.LEAD_FOLLOW_UP, "lead-1", 1_000L))
        assertEquals(CallPhase.PREPARING, s.phase)
        assertEquals("lead-1", s.leadId)

        s = CallStateMachine.reduce(s, CallInput.OutgoingDial("9876543210", "Ravi", CallPurpose.LEAD_FOLLOW_UP, CallSource.APP, 1_500L))
        assertEquals(CallPhase.DIALING, s.phase)

        s = CallStateMachine.reduce(s, CallInput.Answered(3_000L))
        assertEquals(CallPhase.ACTIVE, s.phase)
        assertEquals(3_000L, s.answeredAt)

        CallOutcomeLedger.markSaved(s.sessionId)
        assertTrue(CallOutcomeLedger.wasSaved(s.sessionId))

        s = CallStateMachine.reduce(s, CallInput.Ended(CallInput.EndKind.NORMAL, null, 15_000L))
        assertEquals(CallPhase.ENDED, s.phase)
        assertEquals(EndReason.COMPLETED, s.endReason)
    }

    @Test
    fun mmsLineKeeperDecisionRules() {
        assertEquals(MmsLineKeeper.Decision.TURN_OFF, MmsLineKeeper.decide(loggedIn = false, userTurnedOff = false, lineUsable = true, clockedIn = true))
        assertEquals(MmsLineKeeper.Decision.TURN_OFF, MmsLineKeeper.decide(loggedIn = true, userTurnedOff = true, lineUsable = true, clockedIn = true))
        assertEquals(MmsLineKeeper.Decision.TURN_OFF, MmsLineKeeper.decide(loggedIn = true, userTurnedOff = false, lineUsable = true, clockedIn = false))
        assertEquals(MmsLineKeeper.Decision.KEEP_ON, MmsLineKeeper.decide(loggedIn = true, userTurnedOff = false, lineUsable = true, clockedIn = true))
        assertEquals(MmsLineKeeper.Decision.LEAVE_AS_IS, MmsLineKeeper.decide(loggedIn = true, userTurnedOff = false, lineUsable = true, clockedIn = null))
    }

    @Test
    fun recordingUrlResolvesMfplStorageAndSessionCheck() {
        val base = "https://mg.theairix.com"
        val resolved = RecordingUrl.resolve("https://storage.theairix.com/files/mfpl/uuid-123/call.mp3", base)
        assertEquals("https://mg.theairix.com/api/storage/files/uuid-123?purpose=telecaller.recording&workspaceId=mfpl", resolved)
        assertTrue(RecordingUrl.needsSession(resolved!!, base))
        assertFalse(RecordingUrl.needsSession("https://other.example.com/api/storage/files/uuid-123", base))
    }

    @Test
    fun transcriptSpeakersIdentifiesAgentAndSwapTarget() {
        val data = TranscriptData(
            id = "t1",
            status = "completed",
            entries = listOf(
                TranscriptData.RawTurn("speaker_0", "Hello, I am calling from Manju Groups", 1.0, 4.0),
                TranscriptData.RawTurn("speaker_1", "Yes tell me", 5.0, 7.0),
            ),
            agentSpeakerId = null,
            fullText = null,
        )
        val turns = TranscriptSpeakers.turns(data)
        assertEquals(listOf("Agent", "Customer"), turns.map { it.role })
        assertEquals("1", TranscriptSpeakers.swappedAgentSpeakerId(data))

        val detail = CallDetailParser.parse(JsonParser.parseString("""{"_id":"c1","latestAnalysis":{"status":"failed"}}"""))
        assertNotNull(detail)
        assertTrue(CallDetailParser.canRerun(detail!!, data))
    }

    @Test
    fun outboundDialerAccessAllowsConfiguredConfigWithOmittedActiveOrOutbound() {
        val base = com.manjugroups.m_connect.network.MobileDialerConfigResponse(
            success = true,
            configured = true,
            mapping = com.manjugroups.m_connect.network.MobileDialerMapping(
                extension = "101",
                token = "tok-123",
                active = null,
            ),
            features = com.manjugroups.m_connect.network.MobileDialerFeatures(outbound = null),
        )
        assertTrue(OutboundDialerAccess.eligible(base))
        assertFalse(OutboundDialerAccess.eligible(base.copy(mapping = base.mapping!!.copy(active = false))))
        assertFalse(OutboundDialerAccess.eligible(base.copy(features = base.features!!.copy(outbound = false))))
        assertFalse(OutboundDialerAccess.eligible(base.copy(configured = false)))
    }

    @Test
    fun assignedTelecallerGuardDetectsOtherAssigneeOnly() {
        assertNull(com.manjugroups.m_connect.ui.telecaller.mywork.AssignedTelecallerGuard.otherAssignee("s1", "Manoj", "s1", "Manoj"))
        assertNull(com.manjugroups.m_connect.ui.telecaller.mywork.AssignedTelecallerGuard.otherAssignee(null, null, "s1", "Manoj"))
        assertEquals(
            "Priya",
            com.manjugroups.m_connect.ui.telecaller.mywork.AssignedTelecallerGuard.otherAssignee("s2", "Priya", "s1", "Manoj"),
        )
        assertEquals(
            "another telecaller",
            com.manjugroups.m_connect.ui.telecaller.mywork.AssignedTelecallerGuard.otherAssignee("s2", null, "s1", "Manoj"),
        )
        assertEquals(
            "Priya",
            com.manjugroups.m_connect.ui.telecaller.mywork.AssignedTelecallerGuard.otherAssignee(null, "Priya", "s1", "Manoj"),
        )
    }
}
