package com.manjugroups.m_connect.ui.lens

/**
 * When the full-screen Lens enrollment gate must cover Mconnect.
 *
 * The gate is the server's decision (GET /api/lens/me `task`): "enroll" until
 * the staff member's face is enrolled, "reenroll" while an admin has enabled
 * it. Pure so every rule is unit-tested.
 *
 * - Feature not on the server (404): never.
 * - The server answered this launch: exactly its task (so enrolling, or an
 *   admin enrolling the person, lifts the gate).
 * - Not answered yet: the task cached from the last launch keeps the gate up
 *   at once, so closing and reopening the app cannot skip it, but only while
 *   online. Enrolling needs the network, and attendance must keep working
 *   offline.
 */
object LensGatePolicy {

    fun required(
        serverAnswered: Boolean,
        serverTask: LensSelfRules.Task?,
        unsupported: Boolean,
        cachedTask: LensSelfRules.Task?,
        online: Boolean,
        readFailed: Boolean = false,
    ): LensSelfRules.Task? {
        if (unsupported) return null
        if (serverAnswered) return serverTask
        // The server could not be read (error, not just offline): blocking on a
        // remembered task would lock staff out of attendance with no way to fix it.
        if (readFailed) return null
        return if (online) cachedTask else null
    }

    /** What the gate's button offers for this task and open re-enroll. */
    enum class Action { FULL_ENROLL, FULL_REPLACE, RETAKE_POSES }

    fun action(task: LensSelfRules.Task, allPhotos: Boolean): Action = when {
        task == LensSelfRules.Task.ENROLL -> Action.FULL_ENROLL
        allPhotos -> Action.FULL_REPLACE
        else -> Action.RETAKE_POSES
    }

    /** Task <-> the short string stored on the phone. */
    fun encode(task: LensSelfRules.Task?): String = when (task) {
        LensSelfRules.Task.ENROLL -> "enroll"
        LensSelfRules.Task.REENROLL -> "reenroll"
        null -> ""
    }

    fun decode(raw: String?): LensSelfRules.Task? = LensSelfRules.task(raw)
}
