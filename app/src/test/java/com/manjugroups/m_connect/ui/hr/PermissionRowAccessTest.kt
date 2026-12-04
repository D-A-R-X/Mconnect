package com.manjugroups.m_connect.ui.hr

import com.google.gson.Gson
import com.manjugroups.m_connect.network.PermissionData
import org.junit.Assert.*
import org.junit.Test

class PermissionRowAccessTest {
    private fun row(extra: String = "", owner: String = "b", status: String = "pending") = Gson().fromJson(
        """{"_id":"p","staffId":"$owner","status":"$status"$extra}""", PermissionData::class.java)

    @Test fun ownPendingIsCancellableButNeverSelfApprovableEvenForAdmin() {
        val own = row(owner = "a")
        assertTrue(PermissionRowAccess.canCancel(own, "a"))
        assertFalse(PermissionRowAccess.canAct(own, "a", true))
        assertFalse(PermissionRowAccess.canCancel(row(status = "approved"), "b"))
        assertFalse(PermissionRowAccess.canCancel(row(), "a"))
    }
    @Test fun assigneeCanReviewWithoutGenericGrantAndViewAllIsNotActionAuthority() {
        assertTrue(PermissionRowAccess.canAct(row(",\"pendingWithStaffId\":\"a\""), "a", false))
        assertFalse(PermissionRowAccess.canAct(row(",\"pendingWithStaffId\":\"c\",\"reportingToId\":\"a\""), "a", false))
        assertTrue(PermissionRowAccess.canAct(row(",\"reportingToId\":\"a\""), "a", false))
        assertFalse(PermissionRowAccess.canAct(row(), "a", false))
        assertTrue(PermissionRowAccess.canAct(row(), "a", true))
    }
    @Test fun ownerlessOrAnonymousRowsNeverBecomeMyRequests() {
        val unknown = Gson().fromJson("""{"_id":"unknown","status":"pending"}""", PermissionData::class.java)
        assertFalse(PermissionRowAccess.isOwn(unknown, "a"))
        assertFalse(PermissionRowAccess.canCancel(unknown, "a"))
        assertFalse(PermissionRowAccess.canAct(row(), null, true))
    }
}
