package com.manjugroups.m_connect.ui.hr

import com.manjugroups.m_connect.network.PermissionData

/** Row mirrors are UI hints; the server's live workflow remains authoritative. */
internal object PermissionRowAccess {
    fun isOwn(row: PermissionData, actor: String?) = !actor.isNullOrBlank() && row.staffId == actor
    fun canCancel(row: PermissionData, actor: String?) = isOwn(row, actor) && row.status == "pending"
    fun canAct(row: PermissionData, actor: String?, effectiveAdmin: Boolean): Boolean {
        if (actor.isNullOrBlank() || row.staffId.isNullOrBlank() || row.status != "pending" || isOwn(row, actor)) return false
        val assignee = row.pendingWithStaffId?.takeIf(String::isNotBlank)
            ?: row.currentApproverId?.takeIf(String::isNotBlank) ?: row.reportingToId?.takeIf(String::isNotBlank)
        return effectiveAdmin || assignee == actor
    }
}
