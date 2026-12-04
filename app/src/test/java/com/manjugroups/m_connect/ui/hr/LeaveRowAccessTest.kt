package com.manjugroups.m_connect.ui.hr

import com.google.gson.Gson
import com.manjugroups.m_connect.network.LeaveData
import org.junit.Assert.*
import org.junit.Test

class LeaveRowAccessTest {
    private fun row(extra: String = "", owner: String = "a", status: String = "pending", from: String = "2026-12-03") =
        Gson().fromJson("""{"_id":"l","staffId":"$owner","status":"$status","fromDate":"$from"$extra}""", LeaveData::class.java)

    @Test fun onlyOwnPendingFutureLeaveWithoutAnApprovedStepCanBeCancelled() {
        assertTrue(LeaveRowAccess.canCancel(row(), "a", "2026-12-02"))
        assertFalse(LeaveRowAccess.canCancel(row(), "b", "2026-12-02"))
        assertFalse(LeaveRowAccess.canCancel(row(status = "approved"), "a", "2026-12-02"))
        assertFalse(LeaveRowAccess.canCancel(row(from = "2026-12-02"), "a", "2026-12-02"))
        assertFalse(LeaveRowAccess.canCancel(row(",\"approvalHistory\":[{\"action\":\"approved\"}]"), "a", "2026-12-02"))
    }
    @Test fun assignedReviewerAndLegacyGrantRemainDistinctFromViewAll() {
        assertTrue(LeaveRowAccess.canAct(row(",\"pendingWithStaffId\":\"b\""), "b", false, false))
        assertFalse(LeaveRowAccess.canAct(row(",\"pendingWithStaffId\":\"c\""), "b", false, true))
        assertTrue(LeaveRowAccess.canAct(row(), "b", false, true))
        assertFalse(LeaveRowAccess.canAct(row(), "b", false, false))
        assertFalse(LeaveRowAccess.canAct(row(), "a", true, true))
    }
}
