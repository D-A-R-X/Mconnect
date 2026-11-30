package com.manjugroups.m_connect.ui.telecaller.mywork

import com.manjugroups.m_connect.telecaller.mywork.WorkStage

import org.junit.Assert.*
import org.junit.Test

class MyWorkStageNavigationTest {
    @Test fun fourOrderedLanesKeepExistingStageAndWorkStateWires() {
        val items = MyWorkStageNavigation.items(null, "outcome_pending")
        assertEquals(listOf("yet_to_call", "ai_processing", "outcome_pending", "completed"), items.map { it.wire })
        assertEquals(listOf("call_due", "ai_processing", "outcome_pending", "completed"), items.map { it.workState })
        assertEquals(listOf("To call", "AI", "Outcome", "Done"), items.map { it.label })
        assertEquals(MyWorkStageIcon.entries, items.map { it.icon })
        assertEquals(listOf(false, false, true, false), items.map { it.selected })
        assertEquals(WorkStage.entries.map { it.wire }, items.map { it.wire })
        assertEquals(WorkStage.entries.map { it.workState }, items.map { it.workState })
    }

    @Test fun zeroCountsStayZeroAndMissingCountsRemainUnknown() {
        val counts = mapOf("yet_to_call" to 23, "ai_processing" to 0, "completed" to 4)
        val items = MyWorkStageNavigation.items(counts, "yet_to_call")
        assertEquals(listOf(23, 0, null, 4), items.map { it.count })
        assertTrue(MyWorkStageNavigation.items(null, "completed").all { it.count == null })
        assertEquals(items, MyWorkStageNavigation.items(counts, "yet_to_call"))
    }
    @Test fun unknownSelectionDoesNotSilentlySelectAnotherLane() {
        assertTrue(MyWorkStageNavigation.items(emptyMap(), "unknown").none { it.selected })
    }
}
