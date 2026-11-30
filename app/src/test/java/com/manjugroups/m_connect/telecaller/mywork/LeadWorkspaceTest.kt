package com.manjugroups.m_connect.telecaller.mywork

import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LeadWorkspaceTest {
    private fun parse(raw: String) = LeadVerification.parse(JsonParser.parseString(raw), "lead-a")
    private fun empty() = parse("""{"lead":{"_id":"lead-a"},"calls":[],"legacyFollowups":[]}""")!!
    @Test fun sectionOrderAndLabelsAreExplicit() {
        assertEquals(listOf("Summary", "Profile", "Calls", "Call verification", "History"), LeadWorkspaceSection.entries.map { it.label })
    }
    @Test fun historyNeverTurnsAiSuggestionsIntoSavedDecisions() {
        assertTrue(LeadOutcomeHistory.rows(listOf(TimelineCall("a", summary = "AI follow-up", aiAction = "follow_up"))).isEmpty())
        assertTrue(LeadOutcomeHistory.rows(listOf(TimelineCall("a", confirmedOutcome = "  "))).isEmpty())
        assertTrue(LeadOutcomeHistory.fieldVisitNotice.contains("not available"))
    }
    @Test fun historyUsesSavedTimeThenCallTimeWithoutChangingSource() {
        val calls = listOf(TimelineCall("a", callAt = 50, confirmedOutcome = "follow_up", confirmedRemarks = "Saved note", confirmedByName = "Example staff", confirmedAt = 100),
            TimelineCall("b", callAt = 200, confirmedOutcome = "not_interested"))
        val rows = LeadOutcomeHistory.rows(calls)
        assertEquals(listOf("not_interested", "follow_up"), rows.map { it.outcome })
        assertEquals("Saved note", rows[1].notes)
        assertEquals("Example staff", rows[1].savedBy)
        assertEquals(100L, rows[1].savedAt)
        assertEquals("a", calls[0].callId)
    }
    @Test fun historyKeepsUnknownAttributionUnknown() {
        val row = LeadOutcomeHistory.rows(listOf(TimelineCall(null, confirmedOutcome = "custom_outcome"))).single()
        assertEquals("custom_outcome", row.outcome)
        assertNull(row.savedAt)
        assertNull(row.callAt)
        assertNull(row.savedBy)
        assertNull(row.notes)
    }
    @Test fun selectingHistoryUsesExistingTimelineAndNeverStartsVerification() {
        val source = Source()
        val vm = com.manjugroups.m_connect.ui.telecaller.mywork.MyWorkLeadViewModel(source, "lead-a")
        vm.selectSection(LeadWorkspaceSection.HISTORY)
        assertEquals(LeadWorkspaceSection.HISTORY, vm.section)
        assertEquals(0, source.reads)
        assertEquals(LeadVerificationStatus.IDLE, vm.verification.state.value.status)
        vm.pauseSection()
        vm.selectSection(LeadWorkspaceSection.HISTORY)
        assertEquals(0, source.reads)
    }
    @Test fun emptyIsDifferentFromUnavailableAndMalformed() {
        assertTrue(empty().calls.isEmpty())
        assertNull(parse("null"))
        for (raw in listOf("{}", """{"lead":{"_id":"other"},"calls":[],"legacyFollowups":[]}""",
            """{"lead":{"_id":"lead-a"},"calls":{},"legacyFollowups":[]}""",
            """{"lead":{"_id":"lead-a"},"calls":[{}],"legacyFollowups":[]}""")) {
            assertThrows(IllegalArgumentException::class.java) { parse(raw) }
        }
    }
    @Test fun verificationKeepsAiSeparateFromSavedOutcomeAndLegacyHistory() {
        val data = parse("""{"lead":{"_id":"legacy","coreLeadId":"lead-a"},"calls":[
          {"callId":"call-one","summary":"AI suggestion","nextStep":"AI follow-up","status":"ANSWERED","duration":"45","talkTime":"32",
           "confirmedOutcome":"follow_up","confirmedRemarks":"Staff decision","confirmedByName":"Example reviewer","confirmedAt":123,
           "objections":["Budget"],"linkedFollowup":{"dueDate":"2026-12-01","status":"open"}}],
          "legacyFollowups":[{"_id":"legacy-one","kind":"follow_up","status":"open","notes":"Imported note"}]}""")!!
        val call = data.calls.single()
        assertEquals("AI suggestion", call.feedback)
        assertEquals("Staff decision", call.confirmedNotes)
        assertEquals("follow_up", call.confirmedOutcome)
        assertEquals(32, call.talkSeconds)
        assertEquals("2026-12-01", call.followupDate)
        assertEquals("Imported note", data.legacy.single().notes)
        assertNull(parse("""{"lead":{"_id":"lead-a"},"calls":[{"callId":"c","summary":"Only AI"}],"legacyFollowups":[]}""")!!.calls.single().confirmedOutcome)
    }
    @Test fun ambiguousDuplicateCallIdentityIsUnavailable() {
        assertThrows(IllegalArgumentException::class.java) { parse("""{"lead":{"_id":"lead-a"},"calls":[{"callId":"c"},{"callId":"c","confirmedOutcome":"other"}],"legacyFollowups":[]}""") }
    }
    @Test fun reviewBannerNeverTreatsMissingAiAsReadyOrAiAsSavedOutcome() {
        val noAi = TimelineCall(callId = "current")
        assertEquals("AI summary unavailable", LeadWorkspaceReview.banner("agent_review", noAi)?.title)
        assertEquals("AI review ready", LeadWorkspaceReview.banner("agent_review", noAi.copy(summary = "AI brief"))?.title)
        assertEquals("Call review completed", LeadWorkspaceReview.banner("completed", noAi)?.title)
        assertNull(LeadWorkspaceReview.banner(null, noAi))
    }
    private class Source : MyWorkSource {
        var actor = WorkSessionIdentity.create("token-a", "staff-a", "https://example.test/")
        var reads = 0
        var reply: suspend () -> LeadVerification? = { null }
        override fun requiresSessionBinding() = true
        override fun sessionIdentity() = actor
        override fun forSession(identity: WorkSessionIdentity?): MyWorkSource = this
        override suspend fun verification(leadId: String): LeadVerification? { reads++; return reply() }
        override suspend fun timeline(leadId: String): LeadTimelineData? = error("No extra timeline reads")
        override suspend fun search(query: String, nowMs: Long): List<MissionItem> = error("No phone search")
        override suspend fun mission(filters: WorkFilters, page: Int, nowMs: Long): MissionPage = error("No queue read")
    }
    @Test fun explicitOpenCoalescesAndDoesNotPollOrRetryErrorsOnSheetCycles() = runTest {
        val source = Source()
        val controller = LeadVerificationController(source, "lead-a", backgroundScope) { true }
        assertEquals(0, source.reads)
        controller.activate(); controller.activate(); runCurrent()
        assertEquals(1, source.reads)
        assertEquals(LeadVerificationStatus.UNAVAILABLE, controller.state.value.status)
        controller.deactivate(); controller.activate(); runCurrent()
        assertEquals(1, source.reads)
        source.reply = { empty() }
        controller.activate(force = true); runCurrent()
        assertEquals(2, source.reads)
        assertEquals(LeadVerificationStatus.READY, controller.state.value.status)
    }
    @Test fun lateOldActorAndRetiredPaneCannotPaintOrStartNewReads() = runTest {
        val source = Source()
        val pending = CompletableDeferred<LeadVerification?>()
        source.reply = { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { pending.await() } }
        var usable = true
        val controller = LeadVerificationController(source, "lead-a", backgroundScope) { usable }
        controller.activate(); runCurrent()
        source.actor = WorkSessionIdentity.create("token-b", "staff-b", "https://example.test/")
        usable = false
        controller.sessionChanged(); pending.complete(empty()); runCurrent()
        assertNull(controller.state.value.data)
        controller.activate(force = true); runCurrent()
        assertEquals(1, source.reads)
    }
    @Test fun hiddenSameOwnerRenewalDoesNotFetchUntilVisible() = runTest {
        val source = Source(); source.reply = { empty() }
        val controller = LeadVerificationController(source, "lead-a", backgroundScope) { true }
        controller.activate(); runCurrent(); controller.deactivate()
        assertFalse(controller.owns(controller.state.value))
        controller.refreshIfVisible(); runCurrent()
        assertEquals(1, source.reads)
        source.actor = WorkSessionIdentity.create("renewed", "staff-a", "https://example.test/")
        controller.sessionChanged(); runCurrent()
        assertEquals(1, source.reads)
        controller.activate(); runCurrent()
        assertEquals(2, source.reads)
        assertTrue(controller.owns(controller.state.value))
    }
    @Test fun permissionFailureClearsEarlierRowsWithoutChangingThePrimarySession() = runTest {
        val source = Source(); source.reply = { empty() }
        val original = source.actor
        val controller = LeadVerificationController(source, "lead-a", backgroundScope) { true }
        controller.activate(); runCurrent()
        source.reply = { throw com.manjugroups.m_connect.telecaller.core.TelecallerCoreException.NoTelecallerAccess("Denied") }
        controller.activate(force = true); runCurrent()
        assertEquals(LeadVerificationStatus.FORBIDDEN, controller.state.value.status)
        assertNull(controller.state.value.data)
        assertEquals(original, source.actor)
        assertEquals(2, source.reads)
    }
}
