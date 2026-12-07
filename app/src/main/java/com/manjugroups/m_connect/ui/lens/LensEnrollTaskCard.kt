package com.manjugroups.m_connect.ui.lens

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.databinding.ViewLensEnrollTaskBinding
import com.manjugroups.m_connect.ui.common.pushDetail
import kotlinx.coroutines.launch

/**
 * The pinned "Enroll your face for Lens" / "Re-enroll your face photos" task
 * at the top of Home (docs/lens-self-enrollment-web-api.md §5, §9). It has no
 * close button and shows while GET /api/lens/me returns a task; the rest of
 * the app stays usable. Before the server has self-enrollment (/me is 404) the
 * slot stays empty.
 */
object LensEnrollTaskCard {

    /** Call once from Home's onViewCreated with an empty, gone container. */
    fun attach(host: Fragment, slot: ViewGroup) {
        val binding = ViewLensEnrollTaskBinding.inflate(LayoutInflater.from(slot.context), slot, false)
        slot.removeAllViews()
        slot.addView(binding.root)
        slot.isVisible = false
        host.viewLifecycleOwner.lifecycleScope.launch {
            host.viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                LensMeStore.state.collect { state ->
                    val session = SessionManager(slot.context)
                    val mine = state.staffId != null && state.staffId == session.staffId
                    val card = if (mine) LensSelfRules.taskCard(state.task, state.me?.reenroll) else null
                    // Visibility only changes when the task does, so Home's
                    // spacer/scroll settle isn't disturbed on every refresh.
                    if (card == null) {
                        if (slot.isVisible) slot.isVisible = false
                        return@collect
                    }
                    binding.tvLensTaskTitle.text = card.title
                    binding.tvLensTaskBody.text = card.body
                    binding.btnLensTaskStart.text = card.action
                    binding.btnLensTaskStart.setOnClickListener { open(host) }
                    binding.root.setOnClickListener { open(host) }
                    if (!slot.isVisible) slot.isVisible = true
                }
            }
        }
    }

    /** Call from Home's onResume: re-reads /api/lens/me (throttled). */
    fun refresh(host: Fragment) {
        val ctx = host.context ?: return
        val session = SessionManager(ctx)
        LensMeStore.refresh(ctx, session.bearerToken, session.staffId)
    }

    private fun open(host: Fragment) {
        if (!host.isAdded) return
        host.parentFragmentManager.pushDetail(LensCapturesFragment.newSelf())
    }
}
