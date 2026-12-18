package com.manjugroups.m_connect.ui.telecaller.outcome

import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.LifecycleOwner
import com.manjugroups.m_connect.telecaller.outcome.OutcomeFlow
import com.manjugroups.m_connect.telecaller.outcome.OutcomeTarget
import com.manjugroups.m_connect.ui.common.showOnce
import com.manjugroups.m_connect.ui.marketing.CreateCpVisitBottomSheet
import com.manjugroups.m_connect.ui.marketing.CreateSiteVisitBottomSheet

/**
 * MMS SV / CP outcomes reuse the app's own create sheets, unchanged (the same
 * ones Site Visits / CP Visits open), and hand the created id back to the
 * outcome sheet (web order: create the visit, then outcomes/save with
 * mfplSiteVisitId / mfplHandoffId / mfplCpVisitId).
 *
 * Supports both Fragment hosts (My Work / lead detail) and FragmentActivity
 * hosts (InCallActivity mid-call outcome). Call [register] on creation.
 */
class VisitBookingHost private constructor(
    private val fragmentManager: () -> FragmentManager,
    private val lifecycleOwner: () -> LifecycleOwner,
    private val ready: () -> Boolean,
) {
    constructor(fragment: Fragment) : this({ fragment.childFragmentManager }, { fragment.viewLifecycleOwner }, { fragment.isAdded })
    constructor(activity: FragmentActivity) : this({ activity.supportFragmentManager }, { activity }, { !activity.isFinishing })

    private var pending: Pair<OutcomeFlow, (String, String?) -> Unit>? = null

    fun register() {
        val fm = fragmentManager()
        val owner = lifecycleOwner()
        fm.setFragmentResultListener(CreateSiteVisitBottomSheet.RESULT_CREATED, owner) { _, b ->
            val siteVisitId = b.getString("siteVisitId")?.takeIf { it.isNotBlank() }
            val handoffId = b.getString("handoffId")?.takeIf { it.isNotBlank() }
            if (siteVisitId == null && handoffId == null) return@setFragmentResultListener
            val summary = if (siteVisitId != null) "Site visit created." else "Out-of-station GM handoff requested."
            // SV id travels as "siteVisitId|handoffId" (CallOutcomeSheet splits it).
            deliver(OutcomeFlow.SV, summary, "${siteVisitId.orEmpty()}|${handoffId.orEmpty()}")
        }
        fm.setFragmentResultListener(CreateCpVisitBottomSheet.RESULT_KEY_CREATED, owner) { _, b ->
            // "CP visit already exists" answers openVisitId without creating one: not a new visit.
            val visitId = b.getString("visitId")?.takeIf { it.isNotBlank() && b.getBoolean("success", false) }
                ?: return@setFragmentResultListener
            deliver(OutcomeFlow.CP_VISIT, "CP visit created.", visitId)
        }
    }

    fun book(flow: OutcomeFlow, target: OutcomeTarget, onBooked: (String, String?) -> Unit) {
        if (!ready()) return
        pending = flow to onBooked
        val fm = fragmentManager()
        when (flow) {
            OutcomeFlow.SV -> CreateSiteVisitBottomSheet.newInstance().showOnce(fm, "my_work_outcome_sv")
            OutcomeFlow.CP_VISIT -> CreateCpVisitBottomSheet.newInstance().showOnce(fm, "my_work_outcome_cp")
            else -> pending = null
        }
    }

    private fun deliver(flow: OutcomeFlow, summary: String, id: String) {
        val (want, callback) = pending ?: return
        if (want != flow) return
        pending = null
        callback(summary, id)
    }
}
