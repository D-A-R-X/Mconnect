package com.manjugroups.m_connect.ui.telecaller.mywork

import com.manjugroups.m_connect.telecaller.mywork.WorkStage

enum class MyWorkStageIcon { CALL, AI, OUTCOME, DONE }

data class MyWorkStageNavigationItem(
    val wire: String,
    val workState: String,
    val label: String,
    val icon: MyWorkStageIcon,
    val count: Int?,
    val selected: Boolean,
)

/** Presentation only: the existing stage and work-state wires remain authoritative. */
object MyWorkStageNavigation {
    private val lanes = listOf(
        Triple(WorkStage.TO_CALL, "To call", MyWorkStageIcon.CALL),
        Triple(WorkStage.AI_REVIEW, "AI", MyWorkStageIcon.AI),
        Triple(WorkStage.OUTCOME, "Outcome", MyWorkStageIcon.OUTCOME),
        Triple(WorkStage.COMPLETED, "Done", MyWorkStageIcon.DONE),
    )

    fun items(counts: Map<String, Int>?, selectedWire: String): List<MyWorkStageNavigationItem> =
        lanes.map { (stage, label, icon) ->
            MyWorkStageNavigationItem(
                wire = stage.wire,
                workState = stage.workState,
                label = label,
                icon = icon,
                count = counts?.get(stage.wire),
                selected = selectedWire == stage.wire,
            )
        }
}
