package com.manjugroups.m_connect.ui.lens

import android.animation.ObjectAnimator
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.setFragmentResult
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.fragment.app.viewModels
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.databinding.FragmentLensRequestsBinding
import com.manjugroups.m_connect.databinding.ItemLensRequestBinding
import com.manjugroups.m_connect.network.ApiErrors
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.LensReenrollDecideBody
import com.manjugroups.m_connect.network.LensReenrollQueueItem
import com.manjugroups.m_connect.ui.common.AppBottomSheets
import com.manjugroups.m_connect.ui.common.Floater
import com.manjugroups.m_connect.ui.common.SkeletonLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LensRequestsUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val items: List<LensReenrollQueueItem> = emptyList(),
    val error: String? = null,
    /** requestId being approved / rejected. */
    val busy: String? = null,
)

/** Managers' re-enroll request queue: load, approve, reject. */
class LensRequestsViewModel : ViewModel() {
    private val api = ApiService.create()
    private val _state = MutableStateFlow(LensRequestsUiState())
    val state: StateFlow<LensRequestsUiState> = _state.asStateFlow()

    fun load(token: String, refresh: Boolean = false) {
        _state.update { it.copy(loading = !refresh && it.items.isEmpty(), refreshing = refresh, error = null) }
        viewModelScope.launch {
            try {
                val res = LensBusyRetry.response { api.getLensReenrollRequests(token) }
                val body = res.body()
                if (res.isSuccessful && body != null && body.success != false) {
                    _state.update {
                        it.copy(
                            loading = false,
                            refreshing = false,
                            items = body.items.orEmpty().filter { r -> !r.requestId.isNullOrBlank() },
                        )
                    }
                } else {
                    val message = LensErrors.parse(res.code(), runCatching { res.errorBody()?.string() }.getOrNull()).message
                    _state.update { it.copy(loading = false, refreshing = false, error = message) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, refreshing = false, error = ApiErrors.noticeFor(e, "Couldn't load the requests.").text) }
            }
        }
    }

    fun decide(token: String, requestId: String, approve: Boolean, note: String?, onDone: (Boolean, String) -> Unit) {
        if (_state.value.busy != null) return
        _state.update { it.copy(busy = requestId) }
        viewModelScope.launch {
            val (ok, message) = try {
                val res = api.decideLensReenrollRequest(token, LensReenrollDecideBody(requestId, approve, note?.trim()?.takeIf { it.isNotEmpty() }))
                if (res.isSuccessful && res.body()?.success != false) {
                    true to if (approve) "Approved. They'll see Re-enroll on their Home screen." else "Request rejected."
                } else {
                    false to LensErrors.parse(res.code(), runCatching { res.errorBody()?.string() }.getOrNull()).message
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false to ApiErrors.noticeFor(e, "Couldn't save the decision.").text
            }
            _state.update { s ->
                s.copy(busy = null, items = if (ok) s.items.filter { it.requestId != requestId } else s.items)
            }
            onDone(ok, message)
        }
    }
}

/** HR > Lens Enrollment > Requests (managers only). */
class LensReenrollRequestsFragment : Fragment() {

    private var _binding: FragmentLensRequestsBinding? = null
    private val binding get() = _binding!!
    private val viewModel: LensRequestsViewModel by viewModels()
    private lateinit var session: SessionManager
    private var skeletonAnim: ObjectAnimator? = null
    private val adapter = RequestAdapter(onDecide = ::onDecide)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentLensRequestsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onResume() {
        super.onResume()
        (activity as? com.manjugroups.m_connect.MainActivity)
            ?.setTopBarAppearance(android.graphics.Color.WHITE, true, fullBleed = true)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        session = SessionManager(requireContext())
        if (!LensAccess.canManageReenroll(requireContext(), session)) {
            parentFragmentManager.popBackStack()
            return
        }
        com.manjugroups.m_connect.ui.common.StatusBarInsets.padHeader(binding.lensRequestsHeader, fixedHeight = true)
        binding.rvLensRequests.layoutManager = LinearLayoutManager(requireContext())
        binding.rvLensRequests.adapter = adapter
        binding.lensRequestsSwipe.setOnRefreshListener { viewModel.load(session.bearerToken, refresh = true) }
        if (viewModel.state.value.items.isEmpty()) viewModel.load(session.bearerToken)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect(::render)
            }
        }
    }

    private fun render(state: LensRequestsUiState) {
        val b = _binding ?: return
        if (state.loading) {
            b.lensRequestsSkeletonScroll.isVisible = true
            if (skeletonAnim == null) skeletonAnim = SkeletonLoader.show(b.lensRequestsSkeleton, count = 4)
        } else {
            skeletonAnim?.cancel()
            skeletonAnim = null
            b.lensRequestsSkeleton.removeAllViews()
            b.lensRequestsSkeletonScroll.isVisible = false
        }
        b.lensRequestsSwipe.isRefreshing = state.refreshing
        adapter.busyId = state.busy
        adapter.submitList(state.items)
        adapter.notifyItemRangeChanged(0, adapter.itemCount)
        val empty = !state.loading && state.items.isEmpty()
        b.tvLensRequestsEmpty.isVisible = empty
        b.tvLensRequestsEmpty.text = state.error ?: getString(R.string.lens_requests_empty)
    }

    private fun onDecide(item: LensReenrollQueueItem, approve: Boolean) {
        val id = item.requestId ?: return
        val done: (Boolean, String) -> Unit = { ok, msg ->
            if (ok) {
                Floater.success(msg)
                setFragmentResult(RESULT_KEY, Bundle())
            } else {
                Floater.warning(msg)
            }
        }
        if (approve) {
            viewModel.decide(session.bearerToken, id, approve = true, note = null, onDone = done)
        } else {
            AppBottomSheets.showTextInput(
                ctx = requireContext(),
                title = getString(R.string.lens_reject),
                fields = listOf(getString(R.string.lens_reject_note_hint) to null),
                saveLabel = getString(R.string.lens_reject),
            ) { values ->
                viewModel.decide(session.bearerToken, id, approve = false, note = values.firstOrNull(), onDone = done)
            }
        }
    }

    override fun onDestroyView() {
        skeletonAnim?.cancel()
        skeletonAnim = null
        _binding?.rvLensRequests?.adapter = null
        _binding = null
        super.onDestroyView()
    }

    private class RequestAdapter(
        private val onDecide: (LensReenrollQueueItem, Boolean) -> Unit,
    ) : ListAdapter<LensReenrollQueueItem, RequestAdapter.Holder>(Diff) {

        var busyId: String? = null

        class Holder(val b: ItemLensRequestBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemLensRequestBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = getItem(position)
            val b = holder.b
            b.tvLensReqName.text = item.name?.trim().takeUnless { it.isNullOrEmpty() } ?: "Unnamed staff"
            val date = item.requestedAt?.takeIf { it > 0 }?.let {
                SimpleDateFormat("d MMM, h:mm a", Locale.getDefault()).format(Date(it.toLong()))
            }
            b.tvLensReqMeta.text = listOfNotNull(
                item.employeeCode?.takeIf { it.isNotBlank() },
                item.department?.takeIf { it.isNotBlank() },
                date,
            ).joinToString("  ·  ")
            b.tvLensReqScope.text = LensSelfRules.scopeLabel(item.all, item.poses)
            val reason = item.reason?.trim().orEmpty()
            b.tvLensReqReason.isVisible = reason.isNotEmpty()
            b.tvLensReqReason.text = "“$reason”"
            val busy = busyId != null
            b.btnLensReqApprove.isEnabled = !busy
            b.btnLensReqReject.isEnabled = !busy
            b.btnLensReqApprove.text = if (busyId == item.requestId) "…" else b.root.context.getString(R.string.lens_approve)
            b.btnLensReqApprove.setOnClickListener { onDecide(item, true) }
            b.btnLensReqReject.setOnClickListener { onDecide(item, false) }
        }

        object Diff : DiffUtil.ItemCallback<LensReenrollQueueItem>() {
            override fun areItemsTheSame(oldItem: LensReenrollQueueItem, newItem: LensReenrollQueueItem) =
                oldItem.requestId == newItem.requestId
            override fun areContentsTheSame(oldItem: LensReenrollQueueItem, newItem: LensReenrollQueueItem) = oldItem == newItem
        }
    }

    companion object {
        /** Sent to the staff list after a decision (badges + count change). */
        const val RESULT_KEY = "lens_requests_changed"
    }
}
