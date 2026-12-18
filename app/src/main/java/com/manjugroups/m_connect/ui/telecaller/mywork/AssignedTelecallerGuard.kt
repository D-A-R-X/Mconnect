package com.manjugroups.m_connect.ui.telecaller.mywork

import android.content.Context
import com.manjugroups.m_connect.ui.common.AppBottomSheets

/**
 * Checks whether a lead is currently assigned to a different telecaller than
 * the signed-in user and shows a clear confirmation sheet before placing a call.
 */
object AssignedTelecallerGuard {

    /**
     * Returns the assigned telecaller's display name (or `"another telecaller"`)
     * when the lead belongs to someone else; null when unassigned or assigned to self.
     */
    fun otherAssignee(
        assignedToStaffId: String?,
        assignedToStaffName: String?,
        currentStaffId: String?,
        currentUserName: String?,
    ): String? {
        val assigneeId = assignedToStaffId?.trim()?.takeIf { it.isNotEmpty() }
        val selfId = currentStaffId?.trim()?.takeIf { it.isNotEmpty() }
        val assigneeName = assignedToStaffName?.trim()?.takeIf { it.isNotEmpty() }
        val selfName = currentUserName?.trim()?.takeIf { it.isNotEmpty() }
        if (assigneeId != null && selfId != null) {
            return if (assigneeId == selfId) null else (assigneeName ?: "another telecaller")
        }
        if (assigneeName != null && selfName != null && !assigneeName.equals(selfName, ignoreCase = true)) {
            return assigneeName
        }
        return null
    }

    fun confirmIfAssignedToOther(
        context: Context,
        customerName: String?,
        otherTelecaller: String?,
        proceed: () -> Unit,
    ) {
        if (otherTelecaller.isNullOrBlank()) {
            proceed()
            return
        }
        val who = customerName?.trim()?.takeIf { it.isNotEmpty() } ?: "This lead"
        AppBottomSheets.showConfirm(
            ctx = context,
            title = "Assigned to another telecaller",
            message = "$who is currently assigned to $otherTelecaller. Do you still want to call?",
            confirmLabel = "Call anyway",
            destructive = false,
            cancelLabel = "Cancel",
            onConfirm = proceed,
        )
    }
}
