package com.manjugroups.m_connect.ui.lens

import com.manjugroups.m_connect.network.LensCaptureItem
import com.manjugroups.m_connect.network.LensReenrollGrant
import com.manjugroups.m_connect.network.LensReenrollRequestInfo

/**
 * Lens self-enrollment and re-enroll rules (docs/lens-self-enrollment-web-api.md).
 * Pure: no Android types, so every rule is unit-tested. The server enforces the
 * same rules; these only decide what the app shows.
 */
object LensSelfRules {

    /** IAM permission that makes a non-super-admin a Lens "manager". */
    const val MANAGE_PERMISSION = "lens.reenroll"
    const val REASON_MAX = 300

    /**
     * Super admins and explicit `lens.reenroll` holders see everyone's
     * enrollment and manage re-enroll. Everyone else sees only their own.
     * Deliberately the explicit permission set, not the blanket isAdmin flag.
     */
    fun isManager(role: String?, permissions: Set<String>): Boolean =
        isSuperAdmin(role) || permissions.contains(MANAGE_PERMISSION)

    fun isSuperAdmin(role: String?): Boolean =
        (role ?: "").trim().equals("super-admin", ignoreCase = true)

    /** May this user open [staffId]'s Lens screens? Managers: anyone; others: only themselves. */
    fun canOpenStaff(role: String?, permissions: Set<String>, ownStaffId: String?, staffId: String?): Boolean {
        if (staffId.isNullOrBlank()) return false
        if (isManager(role, permissions)) return true
        return !ownStaffId.isNullOrBlank() && ownStaffId == staffId
    }

    enum class Task { ENROLL, REENROLL }

    fun task(raw: String?): Task? = when (raw?.trim()?.lowercase()) {
        "enroll" -> Task.ENROLL
        "reenroll" -> Task.REENROLL
        else -> null
    }

    /**
     * Poses an open grant lets the staff member retake: the 3 photos the app
     * takes (straight, left, right). Old more_* side views are never retaken
     * (10 Dec, same as iPhone); a grant naming only those leaves nothing to take.
     */
    fun grantedPoses(grant: LensReenrollGrant?): Set<LensPose> {
        if (grant == null) return emptySet()
        if (grant.all == true) return LensPose.guidedOrder.toSet()
        return grant.poses.orEmpty().mapNotNull { LensPose.fromKey(it) }.filter { it in LensPose.guidedOrder }.toSet()
    }

    /** What the self screen offers, from the server's view of the signed-in staff member. */
    data class SelfActions(
        /** First enrollment: full guided head turn, replace off. */
        val enrollFirstTime: Boolean,
        /** Open grant covering every photo: full head turn with replace on. */
        val reenrollAll: Boolean,
        /** Open grant for some poses: single-pose retake of exactly these. */
        val retakePoses: Set<LensPose>,
        /** Ask a manager for a re-enroll. */
        val canRequest: Boolean,
        /** The staff member's own pending request can be withdrawn. */
        val canCancelRequest: Boolean,
    )

    fun selfActions(
        task: Task?,
        grant: LensReenrollGrant?,
        request: LensReenrollRequestInfo?,
        captures: List<LensCaptureItem>,
    ): SelfActions {
        val pending = request?.status == "pending"
        val grantOpen = grant != null
        val all = grant?.all == true
        val hasPhotos = captures.any { !it.captureId.isNullOrBlank() }
        return SelfActions(
            enrollFirstTime = task == Task.ENROLL && !grantOpen,
            reenrollAll = grantOpen && all,
            retakePoses = if (grantOpen && !all) grantedPoses(grant) else emptySet(),
            // Nothing to re-enroll before the first enrollment, and never twice.
            canRequest = !grantOpen && !pending && task != Task.ENROLL && hasPhotos,
            canCancelRequest = pending && !request?.requestId.isNullOrBlank(),
        )
    }

    /** Validation for a re-enroll request; null = OK, else the message to show. */
    fun validateRequest(all: Boolean, poses: Collection<LensPose>, reason: String?): String? {
        if (!all && poses.isEmpty()) return "Tick the photos to redo, or choose All photos."
        if ((reason?.trim()?.length ?: 0) > REASON_MAX) return "Keep the reason under $REASON_MAX characters."
        return null
    }

    /** The reason as sent: trimmed, blank → null. */
    fun cleanReason(reason: String?): String? = reason?.trim()?.takeIf { it.isNotEmpty() }?.take(REASON_MAX)

    /** Poses a request asks to redo: every pose for "all photos", else exactly the listed ones. */
    fun highlightedPoses(all: Boolean?, poses: List<String>?): Set<LensPose> =
        if (all == true) LensPose.entries.toSet() else poses.orEmpty().mapNotNull { LensPose.fromKey(it) }.toSet()

    /** "All photos" or "Straight, Slight left". */
    fun scopeLabel(all: Boolean?, poses: List<String>?): String {
        if (all == true) return "All photos"
        val labels = poses.orEmpty().mapNotNull { LensPose.fromKey(it)?.label }
        return if (labels.isEmpty()) "All photos" else labels.joinToString(", ")
    }

    /** Home's pinned card: title + body, or null when there is no task. */
    data class TaskCard(val title: String, val body: String, val action: String)

    fun taskCard(task: Task?, grant: LensReenrollGrant?): TaskCard? = when (task) {
        Task.ENROLL -> TaskCard(
            title = "Enroll your face for Lens",
            body = "A one-time step: take 3 photos of your face (straight, left and right) so the office cameras can recognise you.",
            action = "Enroll now",
        )
        Task.REENROLL -> TaskCard(
            title = "Re-enroll your face photos",
            body = if (grant?.all == true) {
                "Your admin enabled a fresh enrollment. Take your 3 photos again."
            } else {
                "Your admin asked you to retake: ${scopeLabel(grant?.all, grant?.poses)}."
            },
            action = "Start",
        )
        null -> null
    }
}
