package com.manjugroups.m_connect.ui.telecaller.mywork

/** Presentation receipts only. The MMS dialer (MmsCallLauncher / CallManager) remains the call authority. */
class EmbeddedKeypadState(openOnEntry: Boolean = false) {
    enum class Modal { NONE, KEYPAD, FILTERS, OUTCOME, RESCHEDULE }
    var modal = if (openOnEntry) Modal.KEYPAD else Modal.NONE; private set
    var hostVisible = false
        set(value) {
            if (field && !value) invalidatePreparation()
            field = value
        }
    private var actor: String? = null
    private var bound = false
    private var generation = 0L
    private var modalCleanupTicket: Long? = null
    private var modalCleanupActor: String? = null
    private var preparation: Long? = null
    private var workActivated = false
    var workAllowed = true; private set

    val workVisible get() = workAllowed && hostVisible && modal == Modal.NONE
    val preparing get() = preparation != null
    fun viewReceipt() = generation
    fun ownsView(ticket: Long, value: String?) = hostVisible && modal == Modal.KEYPAD && generation == ticket && actor == value && !value.isNullOrBlank()
    fun ownsModal(ticket: Long, value: String?, expected: Modal) = hostVisible &&
        modal == expected && generation == ticket && actor == value && !value.isNullOrBlank()
    fun dismissOwnedModal(ticket: Long, value: String?, expected: Modal): Boolean {
        if (modalCleanupTicket != ticket || modalCleanupActor != value || actor != value || value.isNullOrBlank() || modal != expected) return false
        return dismiss(expected)
    }
    /** A renewed request actor cannot reuse the old picker's actions or its delayed dismissal. */
    fun retireRescheduleForRenewal(retirePicker: () -> Unit): Boolean {
        if (modal != Modal.RESCHEDULE) return false
        dismiss(Modal.RESCHEDULE) // Release owned coverage synchronously, before a native async callback.
        retirePicker()
        return true
    }
    fun setWorkAllowed(allowed: Boolean) {
        if (workAllowed != allowed) workActivated = false
        workAllowed = allowed
    }
    fun publishWorkVisibility(update: (Boolean) -> Unit) = update(workVisible)
    fun resetViewActivation() { workActivated = false; hostVisible = false; invalidatePreparation() }
    fun bindActor(value: String?, preserveModal: Boolean = false): Boolean {
        if (!bound) { bound = true; actor = value; return false }
        if (actor == value) return false
        actor = value
        modalCleanupTicket = null; modalCleanupActor = null
        if (!preserveModal) modal = Modal.NONE
        invalidatePreparation()
        return true
    }
    /** Shared actual-visible entry: a renewed actor invalidates callbacks, not the owned draft/modal. */
    fun becomeVisible(value: String?): Boolean {
        val changed = bindActor(value, preserveModal = true)
        hostVisible = true
        return changed
    }
    fun request(value: Modal, callBusy: Boolean = false): Boolean {
        if (!hostVisible || modal != Modal.NONE || value == Modal.NONE ||
            (!workAllowed && value != Modal.KEYPAD) ||
            (value == Modal.KEYPAD && (callBusy || actor.isNullOrBlank()))) return false
        generation++
        modal = value
        modalCleanupTicket = generation; modalCleanupActor = actor
        return true
    }
    fun dismiss(value: Modal): Boolean {
        if (modal != value) return false
        modal = Modal.NONE
        modalCleanupTicket = null; modalCleanupActor = null
        invalidatePreparation()
        return true
    }
    fun activateWorkOnce(): Boolean {
        if (!workVisible || workActivated) return false
        workActivated = true
        return true
    }
    fun viewLeaseWanted(automationArmed: Boolean) = automationArmed || (hostVisible && modal == Modal.KEYPAD)
    fun beginPreparation(value: String?): Long? {
        if (!hostVisible || modal != Modal.KEYPAD || value.isNullOrBlank() || actor != value || preparing) return null
        return (++generation).also { preparation = it }
    }
    fun accepts(ticket: Long, value: String?) = hostVisible && modal == Modal.KEYPAD &&
        preparation == ticket && generation == ticket && !value.isNullOrBlank() && actor == value
    fun finishPreparation(ticket: Long) { if (preparation == ticket) preparation = null }
    private fun invalidatePreparation() { generation++; preparation = null }

    companion object {
        /** Match the existing App Library My Work entry; this grants no server/data authority. */
        fun permitsWorkEntry(hasPermission: (String) -> Boolean) = listOf(
            "telecaller.dashboard", "telecaller.followups", "telecaller.externalLeads.viewOwn",
        ).any(hasPermission)
    }
}

/** The original attributed target survives editable digits and view recreation independently. */
class KeypadPurposeBinding {
    var originalTarget: String? = null; private set
    fun bind(normalizedTarget: String?) { originalTarget = normalizedTarget }
    fun matches(normalizedTarget: String) = originalTarget != null && originalTarget == normalizedTarget
}

// MMS: Airix's auto-dial host-callback lease and silent switch painter are not ported (no auto-dial).
