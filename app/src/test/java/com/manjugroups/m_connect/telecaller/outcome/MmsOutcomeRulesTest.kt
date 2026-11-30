package com.manjugroups.m_connect.telecaller.outcome

import com.google.gson.JsonParser
import com.manjugroups.m_connect.telecaller.mywork.MyWorkFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** MMS outcome rules (web my-work-page.tsx outcomeChoices + mms-external-leads.tsx Outcome). */
class MmsOutcomeRulesTest {

    private val target = OutcomeTarget(leadId = "lead1", customerName = "Ravi", source = MyWorkFormat.OutcomeSource(workItemId = "w1"))
    private val now = 1_700_000_000_000L

    @Test
    fun mmsFlowsMatchTheWebInWebOrder() {
        assertEquals(
            listOf(
                OutcomeFlow.FOLLOW_UP, OutcomeFlow.SV, OutcomeFlow.CP_VISIT, OutcomeFlow.BOOKING,
                OutcomeFlow.NOT_INTERESTED, OutcomeFlow.COMPLAINT, OutcomeFlow.JOB_ENQUIRY, OutcomeFlow.INVALID_LEAD,
            ),
            OutcomeRules.visibleFlows(emptyList()),
        )
    }

    @Test
    fun aiSuggestionsMapToMmsFlows() {
        assertEquals(OutcomeFlow.SV, OutcomeRules.suggestedFlow("site_visit"))
        assertEquals(OutcomeFlow.CP_VISIT, OutcomeRules.suggestedFlow("CP"))
        assertEquals(OutcomeFlow.BOOKING, OutcomeRules.suggestedFlow("booking"))
    }

    @Test
    fun notInterestedDifferentPropertyNeedsTypeAndBudget() {
        val base = OutcomeDraft(OutcomeFlow.NOT_INTERESTED)
        assertEquals("Select preferred property type", OutcomeRules.validate(base, now))
        assertEquals("Select budget or choose custom entry", OutcomeRules.validate(base.copy(niPropertyType = "Plot"), now))
        val custom = base.copy(niPropertyType = "Plot", niBudget = MmsNotInterested.CUSTOM_BUDGET)
        assertEquals("Enter the customer's budget", OutcomeRules.validate(custom, now))
        assertNull(OutcomeRules.validate(custom.copy(niCustomBudget = "40 lakhs"), now))
    }

    @Test
    fun notInterestedRemarksMatchTheWebEncoding() {
        val draft = OutcomeDraft(
            OutcomeFlow.NOT_INTERESTED, niPropertyType = "Villa", niLocations = " Kovai, Salem ,Kovai ",
            niPaymentType = "Loan", niBudget = MmsNotInterested.BUDGET_RANGES[1],
        )
        val remarks = OutcomeRules.remarks(draft)!!
        assertTrue(remarks.startsWith("NOT_INTERESTED::"))
        val json = JsonParser.parseString(remarks.removePrefix("NOT_INTERESTED::")).asJsonObject
        assertEquals(0, json.getAsJsonArray("reasons").size())
        assertEquals(listOf("Kovai", "Salem"), json.getAsJsonArray("locations").map { it.asString })
        assertEquals("Villa", json.get("propertyType").asString)
        assertEquals("Loan", json.get("paymentType").asString)
        assertEquals(MmsNotInterested.BUDGET_RANGES[1], json.get("budgetRange").asString)
        assertEquals(mapOf("locationPreferred" to "Kovai, Salem", "budget" to MmsNotInterested.BUDGET_RANGES[1]), OutcomeRules.leadUpdateExtras(draft))
        assertEquals("rejected", OutcomeRules.leadStatusBeforeSave(OutcomeFlow.NOT_INTERESTED))
        assertEquals("cold", OutcomeRules.temperature(draft))
    }

    @Test
    fun notInterestedOtherReasonUsesNotes() {
        val draft = OutcomeDraft(OutcomeFlow.NOT_INTERESTED, niMode = NiMode.OTHER)
        assertEquals("Enter notes for the not interested reason", OutcomeRules.validate(draft, now))
        val json = JsonParser.parseString(
            OutcomeRules.remarks(draft.copy(notes = " Bought elsewhere "))!!.removePrefix("NOT_INTERESTED::"),
        ).asJsonObject
        assertEquals(listOf("Other"), json.getAsJsonArray("reasons").map { it.asString })
        assertEquals("Bought elsewhere", json.get("notes").asString)
        assertTrue(OutcomeRules.leadUpdateExtras(draft).isEmpty())
    }

    @Test
    fun svNeedsTheCreatedVisitAndLinksIt() {
        val draft = OutcomeDraft(OutcomeFlow.SV)
        assertEquals("Create the site visit or GM handoff before completing this call as Site visit.", OutcomeRules.validate(draft, now))
        val created = draft.copy(createdSiteVisitId = "sv1")
        assertNull(OutcomeRules.validate(created, now))
        val request = OutcomeRules.saveRequest(target, created, null)
        assertEquals("site_visit", request["result"])
        assertEquals("hot", request["temperature"])
        assertEquals("sv1", request["mfplSiteVisitId"])
        assertNull(request["mfplCpVisitId"])
        // A GM handoff alone also completes the SV outcome.
        val handoff = draft.copy(createdHandoffId = "h1")
        assertNull(OutcomeRules.validate(handoff, now))
        assertEquals("h1", OutcomeRules.saveRequest(target, handoff, null)["mfplHandoffId"])
    }

    @Test
    fun cpNeedsTheCreatedVisitAndLinksIt() {
        val draft = OutcomeDraft(OutcomeFlow.CP_VISIT)
        assertEquals("Create the CP visit before completing this call as CP visit.", OutcomeRules.validate(draft, now))
        val request = OutcomeRules.saveRequest(target, draft.copy(createdVisitId = "cp1"), null)
        assertEquals("client_place_visit", request["result"])
        assertEquals("warm", request["temperature"])
        assertEquals("cp1", request["mfplCpVisitId"])
        assertNull(request["mfplSiteVisitId"])
    }

    @Test
    fun bookingMarksOnlineBookingHot() {
        val draft = OutcomeDraft(OutcomeFlow.BOOKING, notes = "Pay link sent")
        assertNull(OutcomeRules.validate(draft, now))
        assertEquals("online_booking", OutcomeRules.leadStatusBeforeSave(OutcomeFlow.BOOKING))
        val request = OutcomeRules.saveRequest(target, draft, null)
        assertEquals("booking", request["result"])
        assertEquals("hot", request["temperature"])
        assertEquals("Pay link sent", request["remarks"])
    }

    @Test
    fun invalidLeadAndJobEnquiryAreConfirmOnly() {
        assertNull(OutcomeRules.validate(OutcomeDraft(OutcomeFlow.INVALID_LEAD), now))
        assertNull(OutcomeRules.validate(OutcomeDraft(OutcomeFlow.JOB_ENQUIRY), now))
        assertFalse(OutcomeRules.visibleFlows(emptyList()).contains(OutcomeFlow.SUPPORT))
    }

    @Test
    fun idempotencyKeyChangesWithTheLinkedVisit() {
        val a = OutcomeRules.saveRequest(target, OutcomeDraft(OutcomeFlow.SV, createdSiteVisitId = "sv1"), null)
        val b = OutcomeRules.saveRequest(target, OutcomeDraft(OutcomeFlow.SV, createdSiteVisitId = "sv2"), null)
        assertTrue(OutcomeRules.idempotencyKey(a, "s1", now) != OutcomeRules.idempotencyKey(b, "s1", now))
        assertEquals(OutcomeRules.idempotencyKey(a, "s1", now), OutcomeRules.idempotencyKey(a, "s1", now + 1_000))
    }
}
