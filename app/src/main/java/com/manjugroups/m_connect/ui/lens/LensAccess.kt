package com.manjugroups.m_connect.ui.lens

import android.content.Context
import com.manjugroups.m_connect.auth.SessionManager

/**
 * Who sees what in Lens (docs/lens-self-enrollment-web-api.md §2).
 *
 * - Managers (super admin or `lens.reenroll`): every staff member, and they
 *   manage re-enroll.
 * - Everyone else: only their own enrollment ("My face enrollment"), once the
 *   server has self-enrollment (GET /api/lens/me answered).
 * - Transition: until the server has self-enrollment, today's `lens.enroll`
 *   holders keep the staff list exactly as before, so nobody loses access the
 *   moment the app updates.
 */
object LensAccess {

    const val LEGACY_ENROLL_PERMISSION = "lens.enroll"

    fun isManager(session: SessionManager): Boolean =
        LensSelfRules.isManager(session.role, session.iamPermissions)

    /** Self-enrollment is deployed on the server for this staff member. */
    fun selfSupported(context: Context, session: SessionManager): Boolean =
        LensMeStore.isSupported(context, session.staffId)

    /** The staff directory (everyone's enrollment). */
    fun canSeeStaffList(context: Context, session: SessionManager): Boolean =
        isManager(session) ||
            (session.iamPermissions.contains(LEGACY_ENROLL_PERMISSION) && !selfSupported(context, session))

    /** Manager re-enroll controls show only once the server has the routes. */
    fun canManageReenroll(context: Context, session: SessionManager): Boolean =
        isManager(session) && selfSupported(context, session)

    /** "My face enrollment" (own photos, requests). */
    fun canSeeSelf(context: Context, session: SessionManager): Boolean =
        !session.staffId.isNullOrBlank() && selfSupported(context, session)

    /** Opening [staffId]'s photos / camera. */
    fun canOpenStaff(context: Context, session: SessionManager, staffId: String?): Boolean {
        if (staffId.isNullOrBlank()) return false
        if (canSeeStaffList(context, session)) return true
        return staffId == session.staffId && canSeeSelf(context, session)
    }
}
