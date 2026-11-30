package com.manjugroups.m_connect.telecaller.outcome

import com.google.gson.JsonParser
import com.manjugroups.m_connect.telecaller.mywork.MissionItem
import com.manjugroups.m_connect.telecaller.mywork.MyWorkFormat
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OutcomeLogicTest {

    // 2026-11-26 10:00 IST
    private val now = 1795667400000L

    @Test fun aividaHidesSvCpBooking() {
        // Hidden ids still drop out of the list (kept from Airix; MMS passes none).
        val all = OutcomeFlow.entries.toSet()
        val flows = OutcomeRules.visibleFlows(listOf("sv", "cp_visit", "booking"), supported = all)
        assertFalse(flows.any { it.id in setOf("sv", "cp_visit", "booking") })
        // MMS set, web order (my-work-page.tsx outcomeChoices).
        assertEquals(
            listOf("fu", "sv", "cp_visit", "booking", "ni", "complaint", "job_enquiry", "invalid_lead"),
            OutcomeRules.visibleFlows(emptyList()).map { it.id },
        )
    }

    @Test fun aiSuggestionMapping() {
        assertEquals(OutcomeFlow.FOLLOW_UP, OutcomeRules.suggestedFlow("follow_up"))
        assertEquals(OutcomeFlow.FOLLOW_UP, OutcomeRules.suggestedFlow("FOLLOW-UP"))
        // MMS: SV / CP / Booking are real outcomes (Aivida mapped SV to its field visit).
        assertEquals(OutcomeFlow.SV, OutcomeRules.suggestedFlow("SITE_VISIT"))
        assertEquals(OutcomeFlow.CP_VISIT, OutcomeRules.suggestedFlow("client_place_visit"))
        assertEquals(OutcomeFlow.INVALID_LEAD, OutcomeRules.suggestedFlow("trash"))
        assertEquals(OutcomeFlow.BOOKING, OutcomeRules.suggestedFlow("BOOKING"))
    }

    @Test fun reviewLock() {
        assertTrue(OutcomeRules.reviewReady(MissionItem(id = "work:1", kind = "followup")))
        assertFalse(OutcomeRules.reviewReady(MissionItem(id = "review:1", kind = "call_review", reviewStatus = "ai_processing", workState = "ai_processing")))
        assertTrue(OutcomeRules.reviewReady(MissionItem(id = "review:1", kind = "call_review", reviewStatus = "agent_review", workState = "outcome_pending")))
    }

    @Test fun followUpValidationMatchesWeb() {
        assertEquals("Pick a follow-up date", OutcomeRules.validateFollowUp(null, "10:00", now))
        assertEquals("Pick a follow-up time", OutcomeRules.validateFollowUp("2026-11-27", null, now))
        assertEquals("Pick a valid follow-up date and time", OutcomeRules.validateFollowUp("2026-13-40", "10:00", now))
        assertEquals("Choose a future follow-up date and time (India time)", OutcomeRules.validateFollowUp("2026-11-26", "09:55", now))
        assertNull(OutcomeRules.validateFollowUp("2026-11-26", "10:05", now))
        assertEquals("2026-11-27", OutcomeRules.tomorrow(now))
    }

    @Test fun notInterestedNeedsReasonAndDetail() {
        // MMS Not Interested (web NotInterested dialog): property type + budget, or Other with notes.
        val d = OutcomeDraft(OutcomeFlow.NOT_INTERESTED)
        assertEquals("Select preferred property type", OutcomeRules.validate(d, now))
        assertNull(OutcomeRules.validate(d.copy(niPropertyType = "Plot", niBudget = MmsNotInterested.BUDGET_RANGES[0]), now))
        val other = d.copy(niMode = NiMode.OTHER)
        assertEquals("Enter notes for the not interested reason", OutcomeRules.validate(other, now))
        val remarks = OutcomeRules.remarks(other.copy(notes = " Bought elsewhere "))!!
        assertTrue(remarks.startsWith("NOT_INTERESTED::"))
        val json = JsonParser.parseString(remarks.removePrefix("NOT_INTERESTED::")).asJsonObject
        assertEquals("Other", json.getAsJsonArray("reasons")[0].asString)
        assertEquals("Bought elsewhere", json.get("notes").asString)
    }

    @Test fun temperatureRules() {
        assertEquals("hot", OutcomeRules.temperature(OutcomeDraft(OutcomeFlow.FOLLOW_UP, priority = FollowUpPriority.HIGH)))
        assertEquals("cold", OutcomeRules.temperature(OutcomeDraft(OutcomeFlow.NOT_INTERESTED)))
        assertEquals("warm", OutcomeRules.temperature(OutcomeDraft(OutcomeFlow.COMPLAINT)))
        assertNull(OutcomeRules.temperature(OutcomeDraft(OutcomeFlow.INVALID_LEAD)))
    }

    @Test fun saveRequestUsesTheRowSource() {
        val target = OutcomeTarget.from(MissionItem(id = "work:w1", kind = "followup", leadId = "L1", workItemId = "w1"))!!
        val req = OutcomeRules.saveRequest(target, OutcomeDraft(OutcomeFlow.JOB_ENQUIRY), null)
        assertEquals("L1", req["leadId"])
        assertEquals("w1", req["workItemId"])
        assertEquals("job_enquiry", req["result"])
        assertNull(req["callEntryId"])
    }

    @Test fun visitFlowsNeedTheBookingFirst() {
        val visit = OutcomeDraft(OutcomeFlow.FIX_VISIT)
        assertEquals("Book the field visit first.", OutcomeRules.validate(visit, now))
        assertEquals("Book the online meeting first.", OutcomeRules.validate(OutcomeDraft(OutcomeFlow.ONLINE_MEET), now))
        val summary = OutcomeRules.visitSummary(OutcomeFlow.FIX_VISIT, "2026-11-27", "10:30", "Staff A")
        assertEquals("Field visit scheduled for 27 Nov 10:30 with Staff A.", summary)
        assertEquals("Online meet scheduled.", OutcomeRules.visitSummary(OutcomeFlow.ONLINE_MEET, null, null, ""))
        val booked = visit.copy(createdVisitId = "V1", visitSummary = summary, notes = "Bring brochure")
        assertNull(OutcomeRules.validate(booked, now))
        val target = OutcomeTarget("L1", "Test", MyWorkFormat.OutcomeSource(workItemId = "w1"))
        val req = OutcomeRules.saveRequest(target, booked, null)
        assertEquals("client_place_visit", req["result"])
        assertEquals("V1", req["mfplCpVisitId"])
        assertEquals("warm", req["temperature"])
        assertEquals("$summary Bring brochure", req["remarks"])
        val meet = OutcomeRules.saveRequest(target, OutcomeDraft(OutcomeFlow.ONLINE_MEET, visitSummary = "Online meet scheduled.", createdVisitId = "M1"), null)
        assertEquals("other", meet["result"])
        assertNull(meet["mfplCpVisitId"])
    }

    @Test fun idempotencyKeyIsStableForTheSameContent() {
        val req = mapOf("leadId" to "L1", "result" to "job_enquiry")
        val a = OutcomeRules.idempotencyKey(req, "s1", now)
        assertEquals(a, OutcomeRules.idempotencyKey(req, "s1", now + 30_000))
        // Airix AX-295: no minute bucket; a retry minutes later keeps the key (the saver adds a per-draft nonce).
        assertEquals(a, OutcomeRules.idempotencyKey(req, "s1", now + 61_000))
        assertNotEquals(a, OutcomeRules.idempotencyKey(req + ("remarks" to "x"), "s1", now))
        assertTrue(a.matches(Regex("^outcome:L1:[0-9a-f]{8}$")))
        assertEquals("811c9dc5", OutcomeRules.fnv1a32(""))
        assertEquals("e40c292c", OutcomeRules.fnv1a32("a"))
    }

    @Test fun notConnectedQuickResult() {
        val attempt = MissionItem(
            id = "work:1", kind = "followup", leadId = "L1", phone = "+919000001234",
            lastAttemptAt = now, lastAttemptResult = "no_answer",
        )
        val retry = MissionItem(
            id = "work:2", kind = "followup", leadId = "L1", workState = "call_due",
            isAutomaticRetry = true, autoRetryFollowupId = "F9", autoRetryDueAt = now + 3_600_000,
        )
        val q = NotConnected.quickResult(listOf(attempt, retry), null, "9000001234", startedAt = now - 30_000)!!
        assertEquals("no_answer", q.attemptResult)
        assertEquals("F9", q.retryFollowupId)
        assertEquals("No answer · retry at 11:00", NotConnected.line(q, now))
        // Answered attempts and old attempts don't show the card.
        assertNull(NotConnected.quickResult(listOf(attempt.copy(lastAttemptResult = "answered")), "L1", null, now - 30_000))
        assertNull(NotConnected.quickResult(listOf(attempt), "L1", null, now + 600_000))
    }

    private class FakeSource : OutcomeSource {
        val keys = mutableListOf<String>()
        val calls = mutableListOf<String>()
        var failSave: Exception? = null
        var lastSave: Map<String, Any?>? = null
        override fun staffId() = "s1"
        override suspend fun availableSlots(dueDate: String, leadId: String) = emptyList<FollowUpSlot>()
        override suspend fun createFollowUp(data: Map<String, Any?>): String { calls += "createRow"; return "F1" }
        override suspend fun updateLeadStatus(leadId: String, status: String, remarks: String?, extras: Map<String, Any?>) { calls += "update:$status" }
        override suspend fun saveOutcome(data: Map<String, Any?>, idempotencyKey: String): OutcomeReceipt {
            keys += idempotencyKey
            calls += "save"
            failSave?.let { failSave = null; throw it }
            lastSave = data
            return OutcomeReceipt(true, data["result"] as String?, null)
        }
        override suspend fun rescheduleFollowUp(followupId: String, dueDate: String, dueTime: String) = Unit
    }

    private val target = OutcomeTarget("L1", "Test", MyWorkFormat.OutcomeSource(workItemId = "w1"))

    @Test fun retryAcrossMinutesKeepsKeyButNewActionGetsANewKey() = runBlocking {
        val src = FakeSource().apply { failSave = RuntimeException("uncertain response") }
        var time = now
        val saver = OutcomeSaver(src) { time }
        val input = OutcomeDraft(OutcomeFlow.JOB_ENQUIRY)
        val failed = saver.save(target, input) as OutcomeSaver.Result.Failed
        time += 120_000
        saver.save(target, failed.draft)
        assertEquals(src.keys[0], src.keys[1])
        saver.save(target, input)
        assertNotEquals(src.keys[1], src.keys[2])
    }

    @Test fun sessionSwitchBetweenFollowupAndOutcomeNeverSavesAsNewActor() = runBlocking {
        val base = FakeSource()
        var actor = "s1"
        val source = object : OutcomeSource by base {
            override fun staffId() = actor
            override fun sessionIdentity() = actor
            override suspend fun createFollowUp(data: Map<String, Any?>): String {
                val id = base.createFollowUp(data)
                actor = "s2"
                return id
            }
        }
        try {
            OutcomeSaver(source) { now }.save(target, OutcomeDraft(OutcomeFlow.FOLLOW_UP, followUpDate = "2026-11-27", followUpTime = "11:00"))
            org.junit.Assert.fail("Session switch must cancel the remaining writes")
        } catch (_: kotlinx.coroutines.CancellationException) { }
        assertEquals(listOf("createRow"), base.calls)
        assertTrue(base.keys.isEmpty())
    }

    @Test fun followUpCreatesOnceEvenAcrossRetries() = runBlocking {
        val src = FakeSource().apply { failSave = RuntimeException("network") }
        val saver = OutcomeSaver(src) { now }
        val draft = OutcomeDraft(OutcomeFlow.FOLLOW_UP, followUpDate = "2026-11-27", followUpTime = "11:00")
        val first = saver.save(target, draft) as OutcomeSaver.Result.Failed
        assertEquals("F1", first.draft.createdFollowupId)
        assertTrue(first.message.startsWith("The follow-up is created, but the call outcome was not saved"))
        val second = saver.save(target, first.draft)
        assertTrue(second is OutcomeSaver.Result.Saved)
        assertEquals(listOf("createRow", "save", "save"), src.calls)
        assertEquals("F1", src.lastSave!!["linkedFollowupId"])
        assertEquals("warm", src.lastSave!!["temperature"])
    }

    @Test fun notInterestedUpdatesTheLeadFirst() = runBlocking {
        val src = FakeSource()
        val result = OutcomeSaver(src) { now }.save(
            target,
            OutcomeDraft(OutcomeFlow.NOT_INTERESTED, niPropertyType = "Plot", niBudget = MmsNotInterested.BUDGET_RANGES[0]),
        )
        assertTrue(result is OutcomeSaver.Result.Saved)
        assertEquals(listOf("update:rejected", "save"), src.calls)
        assertFalse(src.lastSave!!.containsKey("linkedFollowupId"))
    }

    @Test fun invalidDraftNeverCallsCore() = runBlocking {
        val src = FakeSource()
        val result = OutcomeSaver(src) { now }.save(target, OutcomeDraft(OutcomeFlow.COMPLAINT))
        assertEquals(OutcomeSaver.Result.Invalid("Enter complaint details"), result)
        assertTrue(src.calls.isEmpty())
    }

    @Test fun parsers() {
        assertEquals("F1", OutcomeParsers.followUpId(JsonParser.parseString("\"F1\"")))
        assertEquals("F2", OutcomeParsers.followUpId(JsonParser.parseString("""{"id":"F2"}""")))
        val slots = OutcomeParsers.slots(JsonParser.parseString(
            """{"dueDate":"2026-11-27","slots":[{"time":"09:30","label":"9:30 AM","available":true},{"time":"09:35","available":false,"reason":"Booked at 09:35"},{"label":"x"}]}""",
        ))
        assertEquals(2, slots.size)
        assertEquals("9:35 AM", slots[1].label)
        assertFalse(slots[1].available)
        val receipt = OutcomeParsers.receipt(JsonParser.parseString("""{"applied":true,"result":"follow_up","workItemAlreadyClosed":"cancelled"}"""))
        assertEquals("cancelled", receipt.workItemAlreadyClosed)
    }

    // ── Support + Other topic (Convex mobile routes) ──

    @Test fun supportValidationMatchesWeb() {
        val d = OutcomeDraft(OutcomeFlow.SUPPORT)
        assertEquals("Enter support query", OutcomeRules.validate(d, now))
        assertEquals("Enter customer email", OutcomeRules.validate(d.copy(notes = "Refund"), now))
        assertEquals("Enter a valid customer email", OutcomeRules.validate(d.copy(notes = "Refund", supportEmail = "nope"), now))
        assertNull(OutcomeRules.validate(d.copy(notes = "Refund", supportEmail = "a@b.co"), now))
        // Email is optional only for "Other support".
        assertNull(OutcomeRules.validate(d.copy(notes = "Q", supportType = SupportType.OTHER), now))
    }

    @Test fun otherTopicValidationMatchesWeb() {
        val d = OutcomeDraft(OutcomeFlow.OTHER_TOPIC)
        assertEquals("Enter the topic of the call", OutcomeRules.validate(d, now))
        assertEquals("Enter the client name", OutcomeRules.validate(d.copy(otherTopic = "Job"), now))
        assertEquals("Choose an organization type", OutcomeRules.validate(d.copy(otherTopic = "Job", otherClientName = "T"), now))
        assertEquals(
            "Add notes about what happened on the call",
            OutcomeRules.validate(d.copy(otherTopic = "Job", otherClientName = "T", otherOrgType = "Clinic"), now),
        )
    }

    @Test fun remarksAndSourceKey() {
        val d = OutcomeDraft(OutcomeFlow.SUPPORT, notes = "Refund please", supportType = SupportType.REFUND, createdTicketId = "SUP-1")
        assertEquals("Support ticket: SUP-1\nSupport type: Refund request\nEmail: Not provided\nDetails: Refund please", OutcomeRules.remarks(d))
        val o = OutcomeDraft(OutcomeFlow.OTHER_TOPIC, otherTopic = "Job", otherClientName = "T", otherOrgType = "Clinic", notes = "n")
        assertEquals("Other topic: Job\nClient: T\nOrganization type: Clinic\nNotes: n", OutcomeRules.remarks(o))
        assertEquals("L1:c9", OutcomeRules.callSourceKey(OutcomeTarget("L1", "T", MyWorkFormat.OutcomeSource(), callId = "c9")))
        assertEquals("L1:e2", OutcomeRules.callSourceKey(OutcomeTarget("L1", "T", MyWorkFormat.OutcomeSource(callEntryId = "e2"))))
        assertEquals("L1:manual", OutcomeRules.callSourceKey(OutcomeTarget("L1", "T", MyWorkFormat.OutcomeSource())))
    }

    private class ConvexFake : OutcomeSource {
        val calls = mutableListOf<String>()
        var failSave = false
        var lastSave: Map<String, Any?>? = null
        override fun staffId() = "s1"
        override suspend fun availableSlots(dueDate: String, leadId: String) = emptyList<FollowUpSlot>()
        override suspend fun createFollowUp(data: Map<String, Any?>) = "F1"
        override suspend fun updateLeadStatus(leadId: String, status: String, remarks: String?, extras: Map<String, Any?>) { calls += "update:$status" }
        override suspend fun saveOutcome(data: Map<String, Any?>, idempotencyKey: String): OutcomeReceipt {
            calls += "save"
            if (failSave) { failSave = false; throw RuntimeException("network") }
            lastSave = data
            return OutcomeReceipt(true, data["result"] as String?, null)
        }
        override suspend fun rescheduleFollowUp(followupId: String, dueDate: String, dueTime: String) = Unit
        override suspend fun raiseSupportTicket(target: OutcomeTarget, draft: OutcomeDraft): String { calls += "ticket"; return "SUP-7" }
        override suspend fun saveOtherTopic(target: OutcomeTarget, draft: OutcomeDraft): String? { calls += "topic"; return "OT1" }
    }

    @Test fun supportRaisesTheTicketOnceThenSavesThenMarksTheLead() = runBlocking {
        val src = ConvexFake().apply { failSave = true }
        val saver = OutcomeSaver(src) { now }
        val draft = OutcomeDraft(OutcomeFlow.SUPPORT, notes = "Refund", supportEmail = "a@b.co")
        val first = saver.save(target, draft) as OutcomeSaver.Result.Failed
        assertEquals("SUP-7", first.draft.createdTicketId)
        assertTrue(first.message.startsWith("Support ticket SUP-7 is raised, but the call outcome was not saved"))
        assertTrue(saver.save(target, first.draft) is OutcomeSaver.Result.Saved)
        assertEquals(listOf("ticket", "save", "save", "update:support"), src.calls)
        assertEquals("support", src.lastSave!!["result"])
        assertTrue((src.lastSave!!["remarks"] as String).startsWith("Support ticket: SUP-7"))
        assertNull(src.lastSave!!["temperature"])
    }

    @Test fun otherTopicSavesTheRowThenTheLeadThenTheOutcome() = runBlocking {
        val src = ConvexFake()
        val draft = OutcomeDraft(OutcomeFlow.OTHER_TOPIC, otherTopic = "Job", otherClientName = "T", otherOrgType = "Clinic", notes = "n")
        assertTrue(OutcomeSaver(src) { now }.save(target, draft) is OutcomeSaver.Result.Saved)
        assertEquals(listOf("topic", "update:other_topic", "save"), src.calls)
        assertEquals("other_topic", src.lastSave!!["result"])
    }
}
