package com.manjugroups.m_connect.telecaller.mywork

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MyWorkFormatTest {

    // 2026-11-26 10:00 IST
    private val now = 1795667400000L

    @Test fun dayKeysAreIst() {
        // 2026-11-25 19:00 UTC is already 26 Nov in IST.
        assertEquals("2026-11-26", MyWorkFormat.dayKey(1795633200000L))
        assertEquals("2026-11-26" to "2026-11-26", MyWorkFormat.dayRange(WorkFilters(), now))
        assertEquals("2026-11-25" to "2026-11-25", MyWorkFormat.dayRange(WorkFilters(datePreset = WorkDatePreset.YESTERDAY), now))
        assertEquals("2026-11-20" to "2026-11-26", MyWorkFormat.dayRange(WorkFilters(datePreset = WorkDatePreset.LAST_7_DAYS), now))
    }

    @Test fun customRangeIsOrdered() {
        val f = WorkFilters(datePreset = WorkDatePreset.CUSTOM, customStart = "2026-11-24", customEnd = "2026-11-10")
        assertEquals("2026-11-10" to "2026-11-24", MyWorkFormat.dayRange(f, now))
    }

    @Test fun missionRequestMatchesTheWebPagePass() {
        val data = MyWorkFormat.missionRequest(WorkFilters(), page = 2, nowMs = now + 75_000)
        assertEquals(now, data["now"]) // bucketed to 2 minutes
        assertEquals(2, data["page"])
        assertEquals(30, data["pageSize"])
        assertEquals("yet_to_call", data["stage"])
        assertEquals("all", data["queueFilter"])
        assertEquals("round", data["dateSort"]) // always sent: core defaults to desc
        assertEquals("all", data["leadStatus"])
        assertNull(data["outcome"])
        assertEquals(false, data["includeStaffOptions"])
    }

    @Test fun outcomeFilterOnlyOnCompleted() {
        val pending = MyWorkFormat.missionRequest(WorkFilters(outcome = "follow_up"), 1, now)
        assertNull(pending["outcome"])
        val done = MyWorkFormat.missionRequest(WorkFilters(stage = WorkStage.COMPLETED, outcome = "follow_up"), 1, now)
        assertEquals("follow_up", done["outcome"])
    }

    @Test fun searchNeedsTwoCharacters() {
        assertNull(MyWorkFormat.searchRequest(" a ", now))
        assertEquals("ab", MyWorkFormat.searchRequest(" ab", now)!!["query"])
        assertEquals(50, MyWorkFormat.searchRequest("ab", now)!!["limit"])
    }

    @Test fun phoneMaskMatchesWeb() {
        assertEquals("90••••1234", MyWorkFormat.maskPhone("9000001234"))
        assertEquals("90••••1234", MyWorkFormat.maskPhone("+91 90000 01234"))
        assertEquals("Phone unavailable", MyWorkFormat.maskPhone(null))
    }

    @Test fun overdueLabel() {
        assertEquals("Overdue 2h 5m", MyWorkFormat.overdueLabel(now - (2 * 60 + 5) * 60_000L, now))
        assertEquals("Overdue 12m", MyWorkFormat.overdueLabel(now - 12 * 60_000L, now))
        assertEquals("Overdue", MyWorkFormat.overdueLabel(null, now))
    }

    @Test fun stateChips() {
        val urgent = MissionItem(id = "work:1", kind = "followup", workState = "call_due", urgent = true, dueAt = now - 600_000)
        assertEquals("Overdue 10m", MyWorkFormat.stateChip(urgent, now).text)
        val abandoned = urgent.copy(id = "abandoned:1", kind = "abandoned")
        assertEquals("Callback overdue", MyWorkFormat.stateChip(abandoned, now).text)
        assertEquals("Outcome pending", MyWorkFormat.stateChip(urgent.copy(urgent = false, workState = "outcome_pending"), now).text)
    }

    @Test fun timeLabelFollowsTheKind() {
        val at = now
        assertEquals("Due 26 Nov 10:00", MyWorkFormat.timeLabel(MissionItem(id = "a", kind = "followup", dueAt = at)))
        assertEquals("Called 26 Nov 10:00", MyWorkFormat.timeLabel(MissionItem(id = "a", kind = "call_review", callAt = at)))
        assertEquals(
            "Completed 26 Nov 10:00",
            MyWorkFormat.timeLabel(MissionItem(id = "a", kind = "followup", status = "completed", completedAt = at)),
        )
    }

    @Test fun phonesInsideTitlesAreMasked() {
        assertEquals("Call back 96••••7113", MyWorkFormat.cleanTitle("Call back 9600717113"))
        assertEquals("Call 90••••1234 now", MyWorkFormat.maskPhonesInText("Call +91 90000 01234 now"))
        // Lead codes (start with 1) stay readable.
        assertEquals("Call back · 1000009865", MyWorkFormat.cleanTitle("Call back · 1000009865"))
    }

    @Test fun cleanTitleDropsFollowUpPrefix() {
        assertEquals("Discuss pricing", MyWorkFormat.cleanTitle("Follow up - Discuss pricing"))
        assertEquals("Call new Facebook lead", MyWorkFormat.cleanTitle("Call new Facebook lead"))
    }

    @Test fun outcomeSourceFromIdPrefix() {
        assertEquals("w1", MyWorkFormat.outcomeSource(MissionItem(id = "work:w1", kind = "followup")).workItemId)
        assertEquals("e1", MyWorkFormat.outcomeSource(MissionItem(id = "review:e1", kind = "call_review")).callEntryId)
        assertEquals("c1", MyWorkFormat.outcomeSource(MissionItem(id = "abandoned:c1", kind = "abandoned")).sourceAbandonedCallId)
        assertEquals("c2", MyWorkFormat.outcomeSource(MissionItem(id = "mobile_missed:c2", kind = "mobile_missed")).sourceAbandonedCallId)
        assertEquals("f1", MyWorkFormat.outcomeSource(MissionItem(id = "followup:f1", kind = "followup")).sourceFollowupId)
    }

    @Test fun callReviewRowsCannotBeCalled() {
        assertFalse(MyWorkFormat.canCall(MissionItem(id = "review:1", kind = "call_review", phone = "9000000000")))
        assertTrue(MyWorkFormat.canCall(MissionItem(id = "work:1", kind = "followup", phone = "9000000000")))
        assertFalse(MyWorkFormat.canCall(MissionItem(id = "work:1", kind = "followup")))
    }

    @Test fun retryChips() {
        val retry = MissionItem(id = "work:1", kind = "followup", isAutomaticRetry = true, autoRetryDueAt = now)
        assertEquals("Automatic retry · 10:00", MyWorkFormat.retryChip(retry)!!.text)
        val noResponse = MissionItem(id = "work:1", kind = "followup", workState = "completed", completionType = "no_response", lastAttemptAt = now)
        assertEquals("No response · tried 10:00", MyWorkFormat.retryChip(noResponse)!!.text)
    }

    @Test fun firstNonEmptyStageMirrorsWebOrder() {
        val page = MissionPage(queueStageCounts = mapOf(
            "followup" to mapOf("yet_to_call" to 0, "outcome_pending" to 2, "ai_processing" to 1, "completed" to 4),
            "call_review" to mapOf("yet_to_call" to 3, "outcome_pending" to 0, "ai_processing" to 2, "completed" to 0),
        ))
        assertEquals(WorkStage.OUTCOME, MyWorkFormat.firstNonEmptyStage(WorkQueue.FOLLOWUP, page, WorkStage.TO_CALL))
        assertEquals(WorkStage.AI_REVIEW, MyWorkFormat.firstNonEmptyStage(WorkQueue.CALL_REVIEW, page, WorkStage.TO_CALL))
    }

    @Test fun parserSurvivesOddFields() {
        val json = """
            {"items":[
              {"id":"work:1","kind":"followup","title":"Follow up","clientName":"Test","missingDetails":"oops",
               "dueAt":"1795667400000","urgent":"yes","phone":9000001234,"repeatCount":2},
              {"kind":"followup"},
              {"id":"review:2","kind":"call_review","missingDetails":["Email",null,""],"agentScore":7.5}
            ],
             "totalItems":2,"totalPages":1,"page":1,"goal":5,"completed":2,"progressPercent":40,
             "stageCounts":{"yet_to_call":1,"completed":"2","bad":{}},
             "queueStageCounts":{"all":{"yet_to_call":1}},
             "summaryCounts":{"followup":1},"canViewTeam":true}
        """.trimIndent()
        val page = MissionParser.page(JsonParser.parseString(json))!!
        assertEquals(2, page.items.size) // the row without an id is dropped, not the list
        val first = page.items[0]
        assertEquals(1795667400000L, first.dueAt)
        assertFalse(first.urgent)
        assertEquals("9000001234", first.phone)
        assertTrue(first.missingDetails.isEmpty())
        assertEquals(listOf("Email"), page.items[1].missingDetails)
        assertEquals(2, page.stageCount(WorkStage.COMPLETED))
        assertEquals(1, page.queueStageCounts["all"]!!["yet_to_call"])
        assertTrue(page.canViewTeam)
    }

    @Test fun searchReturnsAPlainArray() {
        val items = MissionParser.items(JsonParser.parseString("""[{"id":"work:1","kind":"followup"}]"""))
        assertEquals("work:1", items.single().id)
        assertTrue(MissionParser.items(JsonParser.parseString("{}")).isEmpty())
    }
}
