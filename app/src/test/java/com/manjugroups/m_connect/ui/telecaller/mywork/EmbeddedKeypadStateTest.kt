package com.manjugroups.m_connect.ui.telecaller.mywork

import org.junit.Assert.*
import org.junit.Test

class EmbeddedKeypadStateTest {
    @Test fun draftEditingDoesNotBeginPreparationAndOldViewCannotEditNewActor() {
        val state = EmbeddedKeypadState()
        state.becomeVisible("actor-a")
        state.request(EmbeddedKeypadState.Modal.KEYPAD)
        val oldView = state.viewReceipt()
        val draft = KeypadNumberEdit.replace(KeypadEditState("1234", 1, 3), "9")
        assertEquals(KeypadEditState("194", 2, 2), draft)
        assertFalse(state.preparing)
        assertFalse(state.workVisible)
        state.becomeVisible("actor-b")
        var staleEdits = 0
        if (state.ownsView(oldView, "actor-b")) staleEdits++
        assertEquals(0, staleEdits)
    }
    @Test fun actualVisibleReturnBindsRenewedActorAndPreservesModalWhileRejectingEveryOldReceipt() {
        val state = EmbeddedKeypadState()
        state.becomeVisible("actor-a")
        state.request(EmbeddedKeypadState.Modal.KEYPAD)
        val oldConfig = state.viewReceipt()
        val oldPreparation = state.beginPreparation("actor-a")!!
        state.hostVisible = false
        // This is the same production entry called by hidden→visible, without onResume/manual bindActor.
        assertTrue(state.becomeVisible("actor-a-renewed"))
        assertEquals(EmbeddedKeypadState.Modal.KEYPAD, state.modal)
        assertFalse(state.accepts(oldPreparation, "actor-a"))
        assertFalse(state.accepts(oldPreparation, "actor-a-renewed"))
        assertFalse(state.ownsView(oldConfig, "actor-a-renewed"))
        val freshConfig = state.viewReceipt()
        assertTrue(state.ownsView(freshConfig, "actor-a-renewed"))
        val freshPreparation = state.beginPreparation("actor-a-renewed")!!
        assertTrue(state.accepts(freshPreparation, "actor-a-renewed"))
    }

    @Test fun visibleRenewalRetainsFilterModalAndDoesNotReactivateOrResetWork() {
        val state = EmbeddedKeypadState()
        state.becomeVisible("actor-a")
        assertTrue(state.activateWorkOnce())
        state.request(EmbeddedKeypadState.Modal.FILTERS)
        val oldFilter = state.viewReceipt()
        state.hostVisible = false
        state.becomeVisible("actor-a-renewed")
        assertEquals(EmbeddedKeypadState.Modal.FILTERS, state.modal)
        assertFalse(state.ownsModal(oldFilter, "actor-a-renewed", EmbeddedKeypadState.Modal.FILTERS))
        state.dismiss(EmbeddedKeypadState.Modal.FILTERS)
        assertFalse(state.activateWorkOnce())
    }

    @Test fun coldCallOnlyEntryNeverActivatesWorkButKeepsManualKeypadAvailable() {
        val permissions = setOf("telecaller.calls")
        val state = EmbeddedKeypadState(true)
        state.bindActor("actor"); state.hostVisible = true
        state.setWorkAllowed(EmbeddedKeypadState.permitsWorkEntry(permissions::contains))
        var queueStarts = 0
        var polls = 0
        fun visiblePass() {
            if (state.activateWorkOnce()) queueStarts++
            if (state.workVisible) polls++
        }
        visiblePass()
        state.dismiss(EmbeddedKeypadState.Modal.KEYPAD)
        repeat(3) { visiblePass() }
        assertFalse(state.request(EmbeddedKeypadState.Modal.FILTERS))
        assertFalse(state.request(EmbeddedKeypadState.Modal.RESCHEDULE))
        assertTrue(state.request(EmbeddedKeypadState.Modal.KEYPAD))
        assertNotNull(state.beginPreparation("actor"))
        assertEquals(0, queueStarts); assertEquals(0, polls)
        listOf("telecaller.dashboard", "telecaller.followups", "telecaller.externalLeads.viewOwn").forEach {
            assertTrue(EmbeddedKeypadState.permitsWorkEntry(setOf(it)::contains))
        }
        assertFalse(EmbeddedKeypadState.permitsWorkEntry(emptySet<String>()::contains))
    }

    @Test fun firstEngineAttachmentReceivesCurrentVisibilityWithoutAnotherNavigationEvent() {
        val state = EmbeddedKeypadState(); state.bindActor("actor"); state.hostVisible = true
        assertTrue(state.activateWorkOnce())
        val visibility = mutableListOf<Boolean>()
        // Production invokes this immediately after assigning the newly attached engine.
        state.publishWorkVisibility { visibility += it }
        assertEquals(listOf(true), visibility)
        assertTrue(state.request(EmbeddedKeypadState.Modal.KEYPAD))
        state.publishWorkVisibility { visibility += it }
        state.dismiss(EmbeddedKeypadState.Modal.KEYPAD)
        state.publishWorkVisibility { visibility += it }
        assertEquals(listOf(true, false, true), visibility)
        state.setWorkAllowed(false)
        state.publishWorkVisibility { visibility += it }
        assertFalse(visibility.last())
    }

    @Test fun rescheduleReceiptPausesWorkAcrossDateAndTimeAndRejectsLateOrChangedActorCallbacks() {
        val state = EmbeddedKeypadState(); state.bindActor("a"); state.hostVisible = true
        assertTrue(state.request(EmbeddedKeypadState.Modal.RESCHEDULE))
        val dateAndTimeReceipt = state.viewReceipt()
        assertTrue(state.ownsModal(dateAndTimeReceipt, "a", EmbeddedKeypadState.Modal.RESCHEDULE))
        assertFalse(state.workVisible) // date→time keeps this same modal receipt
        assertFalse(state.request(EmbeddedKeypadState.Modal.KEYPAD))
        assertTrue(state.dismissOwnedModal(dateAndTimeReceipt, "a", EmbeddedKeypadState.Modal.RESCHEDULE))
        assertTrue(state.workVisible)
        assertTrue(state.request(EmbeddedKeypadState.Modal.RESCHEDULE))
        val later = state.viewReceipt()
        assertFalse(state.dismissOwnedModal(dateAndTimeReceipt, "a", EmbeddedKeypadState.Modal.RESCHEDULE))
        assertTrue(state.ownsModal(later, "a", EmbeddedKeypadState.Modal.RESCHEDULE))
        state.hostVisible = false
        assertFalse(state.ownsModal(later, "a", EmbeddedKeypadState.Modal.RESCHEDULE))
        assertTrue(state.dismissOwnedModal(later, "a", EmbeddedKeypadState.Modal.RESCHEDULE))
        state.hostVisible = true
        assertTrue(state.workVisible)
        assertFalse(state.ownsModal(later, "a", EmbeddedKeypadState.Modal.RESCHEDULE))
        state.request(EmbeddedKeypadState.Modal.RESCHEDULE)
        val switched = state.viewReceipt()
        state.bindActor("b")
        assertFalse(state.ownsModal(switched, "b", EmbeddedKeypadState.Modal.RESCHEDULE))
        assertFalse(state.dismissOwnedModal(switched, "b", EmbeddedKeypadState.Modal.RESCHEDULE))
    }

    @Test fun renewedActorRetiresOnlyItsRescheduleBeforeRebindingAndPreservesKeypadCoverage() {
        val state = EmbeddedKeypadState(); state.bindActor("a"); state.hostVisible = true
        state.request(EmbeddedKeypadState.Modal.RESCHEDULE)
        val oldPicker = state.viewReceipt()
        var nativeRetirements = 0
        assertTrue(state.retireRescheduleForRenewal { nativeRetirements++ })
        assertEquals(1, nativeRetirements)
        assertEquals(EmbeddedKeypadState.Modal.NONE, state.modal)
        state.becomeVisible("renewed-a")
        assertTrue(state.workVisible)
        assertFalse(state.ownsModal(oldPicker, "a", EmbeddedKeypadState.Modal.RESCHEDULE))
        state.request(EmbeddedKeypadState.Modal.KEYPAD)
        assertFalse(state.retireRescheduleForRenewal { nativeRetirements++ })
        state.becomeVisible("renewed-again-a")
        assertEquals(EmbeddedKeypadState.Modal.KEYPAD, state.modal)
        assertEquals(1, nativeRetirements)
        assertFalse(state.dismissOwnedModal(oldPicker, "renewed-again-a", EmbeddedKeypadState.Modal.RESCHEDULE))
        assertEquals(EmbeddedKeypadState.Modal.KEYPAD, state.modal)
    }

    @Test fun hiddenCleanupReleasesOnlyItsModalWithoutAdmittingAnyStaleAction() {
        val state = EmbeddedKeypadState(); state.bindActor("a"); state.hostVisible = true
        state.request(EmbeddedKeypadState.Modal.RESCHEDULE)
        val original = state.viewReceipt()
        state.hostVisible = false
        assertFalse(state.ownsModal(original, "a", EmbeddedKeypadState.Modal.RESCHEDULE))
        assertFalse(state.workVisible)
        assertTrue(state.dismissOwnedModal(original, "a", EmbeddedKeypadState.Modal.RESCHEDULE))
        state.hostVisible = true
        assertTrue(state.workVisible)
        state.request(EmbeddedKeypadState.Modal.RESCHEDULE)
        val fresh = state.viewReceipt()
        assertFalse(state.dismissOwnedModal(original, "a", EmbeddedKeypadState.Modal.RESCHEDULE))
        assertTrue(state.ownsModal(fresh, "a", EmbeddedKeypadState.Modal.RESCHEDULE))
        state.bindActor("b", preserveModal = true)
        assertFalse(state.ownsModal(fresh, "b", EmbeddedKeypadState.Modal.RESCHEDULE))
        assertFalse(state.dismissOwnedModal(fresh, "a", EmbeddedKeypadState.Modal.RESCHEDULE))
        assertFalse(state.dismissOwnedModal(fresh, "b", EmbeddedKeypadState.Modal.RESCHEDULE))
    }

    @Test fun originalPurposeTargetSurvivesRestoreWithoutAttributingEditedOrUnknownDigits() {
        val original = KeypadPurposeBinding().apply { bind("normalized-original") }
        assertTrue(original.matches("normalized-original"))
        assertFalse(original.matches("normalized-edited"))
        val restored = KeypadPurposeBinding().apply { bind(original.originalTarget) }
        assertFalse(restored.matches("normalized-edited"))
        assertTrue(restored.matches("normalized-original"))
        restored.bind(null) // account switch / no provable original target
        assertFalse(restored.matches("normalized-original"))
    }

    @Test fun coldManualEntryDoesNotLoadQueueOrArmAutomationAndDismissStartsWorkOnlyOnce() {
        val state = EmbeddedKeypadState(openOnEntry = true)
        state.bindActor("actor"); state.hostVisible = true
        var queueStarts = 0; var claims = 0
        val armed = true // presentation must not rewrite the persisted policy
        repeat(3) {
            if (state.activateWorkOnce()) queueStarts++
            if (state.workVisible && armed) claims++
        }
        assertEquals(0, queueStarts); assertEquals(0, claims)
        assertTrue(state.viewLeaseWanted(automationArmed = false))
        assertTrue(state.dismiss(EmbeddedKeypadState.Modal.KEYPAD))
        repeat(3) { if (state.activateWorkOnce()) queueStarts++ }
        assertEquals(1, queueStarts)
        assertTrue(state.request(EmbeddedKeypadState.Modal.KEYPAD))
        assertFalse(state.workVisible); assertTrue(armed)
        state.dismiss(EmbeddedKeypadState.Modal.KEYPAD)
        assertFalse(state.activateWorkOnce()) // no catalogue/store reinitialization
    }

    @Test fun oneModalAndBusyCallGuardDoNotReplaceOutcomesOrCallOwnership() {
        val state = EmbeddedKeypadState(); state.bindActor("actor"); state.hostVisible = true
        assertFalse(state.request(EmbeddedKeypadState.Modal.KEYPAD, callBusy = true))
        assertTrue(state.request(EmbeddedKeypadState.Modal.OUTCOME))
        assertFalse(state.request(EmbeddedKeypadState.Modal.KEYPAD))
        assertFalse(state.dismiss(EmbeddedKeypadState.Modal.KEYPAD))
        assertEquals(EmbeddedKeypadState.Modal.OUTCOME, state.modal)
        state.dismiss(EmbeddedKeypadState.Modal.OUTCOME)
        assertTrue(state.request(EmbeddedKeypadState.Modal.KEYPAD))
        assertFalse(state.request(EmbeddedKeypadState.Modal.KEYPAD))
        state.dismiss(EmbeddedKeypadState.Modal.KEYPAD)
        assertFalse(state.viewLeaseWanted(automationArmed = false))
        assertTrue(state.viewLeaseWanted(automationArmed = true))
        state.hostVisible = false
        assertFalse(state.workVisible)
        assertFalse(state.request(EmbeddedKeypadState.Modal.KEYPAD))
    }

    @Test fun delayedPreparationCannotDispatchAfterDismissActorSwitchOrAnOlderReceipt() {
        val state = EmbeddedKeypadState(true); state.bindActor("a"); state.hostVisible = true
        var dispatches = 0
        val first = state.beginPreparation("a")!!
        assertNull(state.beginPreparation("a"))
        state.dismiss(EmbeddedKeypadState.Modal.KEYPAD)
        if (state.accepts(first, "a")) dispatches++
        state.request(EmbeddedKeypadState.Modal.KEYPAD)
        val second = state.beginPreparation("a")!!
        state.finishPreparation(first)
        assertTrue(state.preparing)
        assertFalse(state.accepts(first, "a"))
        state.hostVisible = false
        assertFalse(state.accepts(second, "a"))
        state.hostVisible = true
        assertFalse(state.accepts(second, "a"))
        assertTrue(state.bindActor("b"))
        if (state.accepts(second, "b")) dispatches++
        assertEquals(0, dispatches)
        state.request(EmbeddedKeypadState.Modal.KEYPAD)
        val valid = state.beginPreparation("b")!!
        if (state.accepts(valid, "b")) dispatches++
        state.finishPreparation(valid)
        assertEquals(1, dispatches)
    }

    @Test fun lateConfigurationCannotRepaintAReopenedSheetOrActivateColdWork() {
        val state = EmbeddedKeypadState(true); state.bindActor("a"); state.hostVisible = true
        val oldConfig = state.viewReceipt()
        state.dismiss(EmbeddedKeypadState.Modal.KEYPAD)
        state.request(EmbeddedKeypadState.Modal.KEYPAD)
        assertFalse(state.ownsView(oldConfig, "a"))
        val freshConfig = state.viewReceipt()
        assertTrue(state.ownsView(freshConfig, "a"))
        state.hostVisible = false
        assertFalse(state.ownsView(freshConfig, "a"))
        assertFalse(state.activateWorkOnce())
        state.resetViewActivation()
        state.hostVisible = true
        assertFalse(state.activateWorkOnce())
    }
}
