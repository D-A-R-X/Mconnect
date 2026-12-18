package com.manjugroups.m_connect.calls

/**
 * Calls whose outcome was already saved from the call screen (mid-call
 * outcome). My Work and the lead workspace check this before their own
 * after-call prompt, so one call never asks for its outcome twice.
 */
object CallOutcomeLedger {
    private const val MAX = 50
    private val saved = LinkedHashSet<Long>()

    @Synchronized
    fun markSaved(sessionId: Long) {
        if (sessionId <= 0L) return
        saved.remove(sessionId)
        saved.add(sessionId)
        while (saved.size > MAX) saved.remove(saved.first())
    }

    @Synchronized
    fun wasSaved(sessionId: Long): Boolean = sessionId > 0L && sessionId in saved
}
