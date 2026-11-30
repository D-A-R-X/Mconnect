package com.manjugroups.m_connect.telecaller.mywork

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class MyWorkReadContractTest {
    @Test fun legacyBusinessErrorsAreNotMistakenForEmptySuccess() {
        assertEquals(MyWorkReadFailure.Kind.FORBIDDEN, MyWorkReadFailure.from(200, null, "FORBIDDEN", null, 1000).kind)
        assertEquals(MyWorkReadFailure.Kind.AUTHENTICATION, MyWorkReadFailure.from(200, null, "unauthorized", null, 1000).kind)
        assertEquals(MyWorkReadFailure.Kind.RATE_LIMITED, MyWorkReadFailure.from(200, null, "rate limit exceeded", null, 1000).kind)
        assertEquals(MyWorkReadFailure.Kind.UNAVAILABLE, MyWorkReadFailure.from(503, null, "private server details", null, 1000).kind)
        assertFalse(MyWorkReadFailure.from(503, null, "private server details", null, 1000).message!!.contains("private server details"))
    }
    @Test fun retryAfterSecondsAndHttpDateAreRespectedWithoutOverflow() {
        assertEquals(11000L, MyWorkReadFailure.from(429, null, null, "10", 1000).retryAtMs)
        assertEquals(10000L, MyWorkReadFailure.from(503, null, null, "Thu, 01 Jan 1970 00:00:10 GMT", 1000).retryAtMs)
        assertNull(MyWorkReadFailure.from(429, null, null, "-5", 1000).retryAtMs)
        assertNull(MyWorkReadFailure.from(429, null, null, "invalid", 1000).retryAtMs)
        assertEquals(Long.MAX_VALUE, MyWorkReadFailure.from(429, null, null, Long.MAX_VALUE.toString(), 1000).retryAtMs)
    }
    @Test fun menuRequiresOwnReadRatherThanDialerOrAllAliases() {
        assertTrue(MyWorkReadContract.canOpen(false, setOf("telecaller.externalLeads.viewOwn")))
        for (permission in listOf("telecaller.calls", "telecaller.externalLeads.viewAll", "telecaller.myWork.readOwn")) {
            assertFalse(MyWorkReadContract.canOpen(false, setOf(permission)))
        }
    }
    @Test fun effectiveAdminCanOpenWithServerStillAuthoritative() {
        assertTrue(MyWorkReadContract.canOpen(true, emptySet()))
    }
    @Test fun missionUsesRegisteredMmsFieldsWithoutViewerOverride() {
        val data = MyWorkReadQuery("2026-11-30", "2026-11-30").mission(1, 1796016600000L)
        assertEquals(30, data["pageSize"])
        assertEquals("yet_to_call", data["stage"])
        assertEquals("all", data["queueFilter"])
        assertFalse(data.containsKey("viewerStaffId"))
        assertFalse(data.containsKey("selectedStaffId"))
    }
    @Test fun everyPageRetainsExactFilterTuple() {
        val query = MyWorkReadQuery("2026-11-01", "2026-11-30", "completed", "followup")
        val first = query.mission(1, 1000).toMutableMap().apply { remove("page") }
        val next = query.mission(2, 1000).toMutableMap().apply { remove("page") }
        assertEquals(first, next)
    }
    @Test fun unsupportedAirixFilterIsRefused() {
        assertThrows(IllegalArgumentException::class.java) { MyWorkReadQuery("2026-11-30", "2026-11-30", queue = "healthcare") }
    }
    @Test fun invalidDateAndPageAreRefused() {
        assertThrows(IllegalArgumentException::class.java) { MyWorkReadQuery("2026-02-30", "2026-11-30") }
        assertThrows(IllegalArgumentException::class.java) { MyWorkReadQuery("2026-11-30", "2026-11-30").mission(0, 1000) }
    }
    @Test fun searchUsesArrayAndRetainsDistinctBusinessIds() {
        val rows = MyWorkReadContract.search(JsonParser.parseString("""[{"id":"work-1","leadId":"mirror-lead","coreLeadId":"core-lead","workItemId":"durable-work","callId":"mirror-call","coreCallId":"core-call","clientName":"Synthetic","workState":"call_due"}]"""))
        assertEquals("work-1", rows.single().id)
        assertEquals("mirror-lead", rows.single().leadId)
        assertEquals("core-lead", rows.single().coreLeadId)
        assertEquals("durable-work", rows.single().workItemId)
        assertEquals("mirror-call", rows.single().callId)
        assertEquals("core-call", rows.single().coreCallId)
    }
    @Test fun malformedReadIsNotPresentedAsEmptySuccess() {
        for (body in listOf("{}", "null", "[{\"id\":42}]", "[{\"id\":\"\"}]")) {
            assertThrows(IllegalArgumentException::class.java) { MyWorkReadContract.search(JsonParser.parseString(body)) }
        }
    }
    @Test fun unavailableCountsRemainUnknownAndNeverBecomeListSize() {
        val page = MyWorkReadContract.page(JsonParser.parseString("""{"items":[],"page":1,"pageSize":30,"totalItems":91,"totalPages":4,"countsAvailable":false,"stageCounts":{"yet_to_call":91},"sourceComplete":false,"itemsCapped":true,"projectionPending":true,"rollupRefreshing":false}"""))
        assertNull(page.stageCounts)
        assertEquals(91, page.totalItems)
        assertFalse(page.sourceComplete)
        assertTrue(page.itemsCapped)
        assertTrue(page.projectionPending)
    }
    @Test fun serverCountsArePreservedWithoutRecountingRows() {
        val page = MyWorkReadContract.page(JsonParser.parseString("""{"items":[],"page":1,"pageSize":30,"totalItems":91,"totalPages":4,"countsAvailable":true,"stageCounts":{"yet_to_call":65,"ai_processing":2,"outcome_pending":4,"completed":20},"sourceComplete":true,"itemsCapped":false,"projectionPending":false,"rollupRefreshing":false}"""))
        assertEquals(65, page.stageCounts?.get("yet_to_call"))
        assertEquals(20, page.stageCounts?.get("completed"))
    }
    @Test fun absentPageMetadataIsNotFabricated() {
        assertThrows(IllegalArgumentException::class.java) { MyWorkReadContract.page(JsonParser.parseString("{\"items\":[]}")) }
    }
    @Test fun summaryDoesNotTreatPendingPlusCompletedAsTotal() {
        val summary = MyWorkReadContract.summary(JsonParser.parseString("""{"pending":3,"completed":4,"total":12,"toCall":3,"aiReview":2,"outcomePending":3,"ready":false,"capped":true}"""))
        assertEquals(12, summary.total)
        assertEquals(3, summary.pending)
        assertFalse(summary.ready)
        assertTrue(summary.capped)
    }
}
