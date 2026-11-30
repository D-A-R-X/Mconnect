package com.manjugroups.m_connect.telecaller.mywork

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** AX-276: telecaller + organization-type filters, active-filter count / chips, selectionAdjusted. */
class MyWorkScopeFiltersTest {

    // 2026-11-26 10:00 IST
    private val now = 1795667400000L

    private val defaultMissionKeys = listOf(
        "now", "startDayKey", "endDayKey", "page", "pageSize", "stage", "queueFilter",
        "leadStatus", "dateSort", "outcome", "includeStaffOptions",
    )

    // ── Request bodies ───────────────────────────────────────────────────

    @Test fun defaultMissionRequestIsUnchanged() {
        val data = MyWorkFormat.missionRequest(WorkFilters(), 1, now)
        assertEquals(defaultMissionKeys, data.keys.toList())
        assertFalse(data.containsKey("selectedStaffId"))
        assertFalse(data.containsKey("organizationType"))
        assertEquals("round", data["dateSort"])
    }

    @Test fun missionRequestSendsTelecallerAndOrgType() {
        val f = WorkFilters(selectedStaffId = "staff_42", selectedStaffName = "Priya", organizationType = "clinic")
        val data = MyWorkFormat.missionRequest(f, 2, now)
        assertEquals("staff_42", data["selectedStaffId"])
        assertEquals("clinic", data["organizationType"])
        // Everything else is as before.
        assertEquals(defaultMissionKeys + listOf("selectedStaffId", "organizationType"), data.keys.toList())
        assertFalse(data.containsKey("selectedStaffName"))
    }

    @Test fun othersIsSentAsOther() {
        val data = MyWorkFormat.missionRequest(WorkFilters(organizationType = WORK_ORG_TYPE_OTHER), 1, now)
        assertEquals("other", data["organizationType"])
        assertFalse(data.containsKey("selectedStaffId"))
    }

    @Test fun allOrBadOrgTypeIsOmitted() {
        listOf("all", "", "  ", "Vendor / Supplier", "Government").forEach { v ->
            val data = MyWorkFormat.missionRequest(WorkFilters(organizationType = v), 1, now)
            assertFalse("org type '$v' must not be sent", data.containsKey("organizationType"))
        }
        assertEquals("custom_eye_care", MyWorkFormat.orgTypeParam("custom_eye_care"))
        assertEquals("ybe", MyWorkFormat.orgTypeParam("YBE"))
    }

    @Test fun blankStaffIdIsOmitted() {
        val data = MyWorkFormat.missionRequest(WorkFilters(selectedStaffId = " "), 1, now)
        assertFalse(data.containsKey("selectedStaffId"))
    }

    @Test fun defaultSearchRequestIsUnchanged() {
        assertEquals(listOf("now", "query", "limit"), MyWorkFormat.searchRequest("ab", now)!!.keys.toList())
        assertEquals(listOf("now", "query", "limit"), MyWorkFormat.searchRequest("ab", now, WorkFilters())!!.keys.toList())
        assertNull(MyWorkFormat.searchRequest("a", now, WorkFilters(selectedStaffId = "s1")))
    }

    @Test fun searchRequestSendsTelecallerAndOrgType() {
        val data = MyWorkFormat.searchRequest("ab", now, WorkFilters(selectedStaffId = "s1", organizationType = "hospital"))!!
        assertEquals("s1", data["selectedStaffId"])
        assertEquals("hospital", data["organizationType"])
        assertEquals(50, data["limit"])
    }

    @Test fun orgTypeCatalogueIsCodes() {
        assertEquals(WORK_ORG_TYPE_ALL, WORK_ORG_TYPES.first().first)
        assertEquals(WORK_ORG_TYPE_OTHER, WORK_ORG_TYPES.last().first)
        val code = Regex("^[a-z][a-z_]*$")
        WORK_ORG_TYPES.forEach { (value, label) ->
            assertTrue(value, code.matches(value))
            assertTrue(label.isNotBlank())
        }
        assertEquals("Others", MyWorkFormat.orgTypeLabel("other"))
        assertEquals("Diagnostic centre", MyWorkFormat.orgTypeLabel("diagnostic_center"))
        assertNull(MyWorkFormat.orgTypeLabel(null))
    }

    // ── Active-filter count / chips / clear ──────────────────────────────

    @Test fun activeCountIsZeroByDefault() {
        assertEquals(0, WorkFilters().activeSheetFilters)
        assertTrue(MyWorkFormat.activeFilters(WorkFilters(), now).isEmpty())
        // Stage and work type have their own controls; they never count.
        assertEquals(0, WorkFilters(stage = WorkStage.OUTCOME, queue = WorkQueue.FOLLOWUP).activeSheetFilters)
    }

    @Test fun activeCountIncludesTelecallerAndOrgType() {
        assertEquals(1, WorkFilters(selectedStaffId = "s1").activeSheetFilters)
        assertEquals(1, WorkFilters(organizationType = "clinic").activeSheetFilters)
        val all = WorkFilters(
            stage = WorkStage.COMPLETED,
            datePreset = WorkDatePreset.YESTERDAY,
            sort = WorkSort.NEWEST,
            leadStatus = "hot",
            outcome = "follow_up",
            selectedStaffId = "s1",
            selectedStaffName = "Priya",
            organizationType = "clinic",
        )
        assertEquals(6, all.activeSheetFilters)
        val chips = MyWorkFormat.activeFilters(all, now)
        assertEquals(all.activeSheetFilters, chips.size)
        assertEquals(
            listOf("Priya", "Yesterday", "Newest call first", "Clinic", "Hot", "Follow-up / Online meet"),
            chips.map { it.label },
        )
    }

    @Test fun outcomeOnlyCountsOnCompleted() {
        assertEquals(0, WorkFilters(outcome = "follow_up").activeSheetFilters)
        assertTrue(MyWorkFormat.activeFilters(WorkFilters(outcome = "follow_up"), now).isEmpty())
    }

    @Test fun clearingAChipResetsOnlyThatFilter() {
        val f = WorkFilters(
            datePreset = WorkDatePreset.CUSTOM, customStart = "2026-11-01", customEnd = "2026-11-05",
            selectedStaffId = "s1", selectedStaffName = "Priya", organizationType = "clinic", leadStatus = "warm",
        )
        val noStaff = MyWorkFormat.clear(f, MyWorkFormat.FilterKey.STAFF)
        assertNull(noStaff.selectedStaffId)
        assertNull(noStaff.selectedStaffName)
        assertEquals("clinic", noStaff.organizationType)
        val noDate = MyWorkFormat.clear(f, MyWorkFormat.FilterKey.DATE)
        assertEquals(WorkDatePreset.TODAY, noDate.datePreset)
        assertNull(noDate.customStart)
        assertNull(noDate.customEnd)
        assertEquals("s1", noDate.selectedStaffId)
        assertNull(MyWorkFormat.clear(f, MyWorkFormat.FilterKey.ORG_TYPE).organizationType)
        assertEquals("all", MyWorkFormat.clear(f, MyWorkFormat.FilterKey.LEAD_STATUS).leadStatus)
    }

    @Test fun clearAllKeepsStageAndWorkType() {
        val f = WorkFilters(
            stage = WorkStage.COMPLETED, queue = WorkQueue.ABANDONED, sort = WorkSort.OLDEST,
            selectedStaffId = "s1", organizationType = "lab", outcome = "trash",
        )
        assertEquals(WorkFilters(stage = WorkStage.COMPLETED, queue = WorkQueue.ABANDONED), MyWorkFormat.clearAll(f))
    }

    // ── Telecaller picker / selectionAdjusted ────────────────────────────

    @Test fun selectionAdjustedResetsToAllTelecallers() {
        val picked = WorkFilters(selectedStaffId = "s9", selectedStaffName = "Out of scope", organizationType = "clinic")
        val reset = MyWorkFormat.afterSelectionAdjusted(picked, MissionPage(selectionAdjusted = true))!!
        assertNull(reset.selectedStaffId)
        assertNull(reset.selectedStaffName)
        assertEquals("clinic", reset.organizationType) // other filters stay
        assertNull(MyWorkFormat.afterSelectionAdjusted(picked, MissionPage(selectionAdjusted = false)))
        assertNull(MyWorkFormat.afterSelectionAdjusted(WorkFilters(), MissionPage(selectionAdjusted = true)))
    }

    @Test fun pickerVisibleOnlyForTeamViewers() {
        assertFalse(MyWorkFormat.showStaffPicker(canViewTeam = false, filters = WorkFilters()))
        assertTrue(MyWorkFormat.showStaffPicker(canViewTeam = true, filters = WorkFilters()))
        // A stale pick can still be cleared.
        assertTrue(MyWorkFormat.showStaffPicker(canViewTeam = false, filters = WorkFilters(selectedStaffId = "s1")))
    }

    @Test fun pickerFallsBackToMissionStaffOptions() {
        val fallback = listOf(WorkStaffOption("s2", "B"))
        assertEquals(fallback, MyWorkFormat.staffPickerOptions(null, fallback))
        assertEquals(fallback, MyWorkFormat.staffPickerOptions(emptyList(), fallback))
        val live = listOf(WorkStaffOption("s1", "A"))
        assertEquals(live, MyWorkFormat.staffPickerOptions(live, fallback))
    }

    // ── Parsing ──────────────────────────────────────────────────────────

    @Test fun parsesSelectionAdjustedAndStaffOptions() {
        val page = MissionParser.page(
            JsonParser.parseString(
                """{"items":[],"canViewTeam":true,"selectionAdjusted":true,
                   "staffOptions":[{"staffId":"s1","name":"Priya","employeeId":"EMP1","designation":"Telecaller"},
                                   {"staffId":"s1","name":"dup"},{"name":"no id"}]}""",
            ),
        )!!
        assertTrue(page.canViewTeam)
        assertTrue(page.selectionAdjusted)
        assertEquals(listOf("s1"), page.staffOptions.map { it.staffId })
        assertEquals("EMP1 · Telecaller", page.staffOptions.single().sublabel)
        // Old replies without the fields still parse to the defaults.
        val old = MissionParser.page(JsonParser.parseString("""{"items":[]}"""))!!
        assertFalse(old.selectionAdjusted)
        assertTrue(old.staffOptions.isEmpty())
    }

    @Test fun parsesStaffDirectory() {
        val dir = MissionParser.staffDirectory(
            JsonParser.parseString(
                """{"scope":"team","canViewTeam":true,"staffOptions":[{"staffId":"a","name":"Anu"},{"staffId":"b","name":"Bala","designation":"Lead"}]}""",
            ),
        )!!
        assertEquals("team", dir.scope)
        assertTrue(dir.canViewTeam)
        assertEquals(listOf("Anu", "Bala"), dir.staffOptions.map { it.name })
        assertNull(dir.staffOptions[0].sublabel)
        assertEquals("Lead", dir.staffOptions[1].sublabel)
        assertNull(MissionParser.staffDirectory(JsonParser.parseString("[]")))
    }
}
