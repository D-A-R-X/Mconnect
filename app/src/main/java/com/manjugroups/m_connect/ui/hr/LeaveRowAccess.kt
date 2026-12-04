package com.manjugroups.m_connect.ui.hr

import com.manjugroups.m_connect.network.LeaveData

internal object LeaveRowAccess {
    fun canCancel(row: LeaveData, actor: String?, todayIst: String): Boolean =
        !actor.isNullOrBlank() && row.staffId == actor && row.status == "pending" &&
            !row.fromDate.isNullOrBlank() && row.fromDate > todayIst &&
            row.approvalHistory.orEmpty().none { it.action == "approved" }

    fun canAct(row: LeaveData, actor: String?, effectiveAdmin: Boolean, approveGrant: Boolean): Boolean {
        if (actor.isNullOrBlank() || row.staffId.isNullOrBlank() || row.staffId == actor || row.status != "pending") return false
        val assignee = row.pendingWithStaffId?.takeIf(String::isNotBlank) ?: row.currentApproverId?.takeIf(String::isNotBlank)
        return effectiveAdmin || if (assignee != null) assignee == actor else approveGrant
    }
}
