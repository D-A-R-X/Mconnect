package com.manjugroups.m_connect.ui.telecaller.review

import android.animation.ObjectAnimator
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.databinding.FragmentCallsBinding
import com.manjugroups.m_connect.databinding.ItemWorkCallBinding
import com.manjugroups.m_connect.telecaller.core.TelecallerCoreException
import com.manjugroups.m_connect.telecaller.mywork.CallTalkTime
import com.manjugroups.m_connect.telecaller.mywork.MyWorkFormat
import com.manjugroups.m_connect.telecaller.review.CallDetail
import com.manjugroups.m_connect.telecaller.review.CallsQuery
import com.manjugroups.m_connect.telecaller.review.CoreReviewSource
import com.manjugroups.m_connect.telecaller.review.ReviewSource
import com.manjugroups.m_connect.ui.common.SkeletonLoader
import com.manjugroups.m_connect.ui.common.dismissRefresh
import com.manjugroups.m_connect.ui.common.pushDetail
import com.manjugroups.m_connect.ui.common.setupPullToRefresh
import com.manjugroups.m_connect.ui.telecaller.mywork.ChoiceChips
import com.manjugroups.m_connect.ui.telecaller.mywork.DialerChrome
import com.manjugroups.m_connect.ui.telecaller.mywork.WorkChips
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class CallsTab(val label: String, val status: String?) {
    ALL("All", null),
    ANSWERED("Answered", "answered"),
    MISSED("Missed", "abandoned_all"),
    MOBILE("Mobile", "mobile_missed"),
}

enum class CallsRange(val label: String, val days: Int) { TODAY("Today", 0), WEEK("Last 7 days", 6), MONTH("Last 30 days", 29) }

data class CallsUiState(
    val tab: CallsTab = CallsTab.ALL,
    val range: CallsRange = CallsRange.TODAY,
    val rows: List<CallDetail> = emptyList(),
    val cursor: String? = null,
    val done: Boolean = false,
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val loadingMore: Boolean = false,
    val error: String? = null,
)

class CallsViewModel(private val source: ReviewSource, private val scope: String) : ViewModel() {
    private val _state = MutableStateFlow(CallsUiState())
    val state: StateFlow<CallsUiState> = _state.asStateFlow()
    private var job: Job? = null
    private var generation = 0

    fun set(tab: CallsTab = _state.value.tab, range: CallsRange = _state.value.range) {
        if (tab == _state.value.tab && range == _state.value.range && _state.value.rows.isNotEmpty()) return
        _state.update { it.copy(tab = tab, range = range, rows = emptyList(), cursor = null, done = false, loading = true, error = null) }
        load(reset = true)
    }

    fun refresh() {
        _state.update { it.copy(refreshing = true) }
        load(reset = true)
    }

    fun loadMore() {
        val s = _state.value
        if (s.done || s.loadingMore || s.loading || job?.isActive == true) return
        _state.update { it.copy(loadingMore = true) }
        load(reset = false)
    }

    private fun load(reset: Boolean) {
        if (reset) { generation++; job?.cancel() }
        val gen = generation
        val s = _state.value
        val now = System.currentTimeMillis()
        val query = CallsQuery(
            status = s.tab.status,
            dateFrom = MyWorkFormat.dayKey(now - s.range.days * 24 * 60 * 60_000L),
            dateTo = MyWorkFormat.dayKey(now),
            callScope = scope,
        )
        job = viewModelScope.launch {
            try {
                val page = source.calls(query, if (reset) null else s.cursor)
                if (gen != generation) return@launch
                _state.update {
                    it.copy(
                        rows = if (reset) page.rows else it.rows + page.rows,
                        cursor = page.nextCursor, done = page.done,
                        loading = false, refreshing = false, loadingMore = false, error = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (gen != generation) return@launch
                _state.update {
                    it.copy(
                        loading = false, refreshing = false, loadingMore = false,
                        error = if (e is TelecallerCoreException) e.message else "Could not load calls. Check your connection.",
                    )
                }
            }
        }
    }

    companion object {
        fun factory(source: ReviewSource, scope: String) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = CallsViewModel(source, scope) as T
        }
    }
}

class CallsFragment : Fragment() {

    private var _binding: FragmentCallsBinding? = null
    private val binding get() = _binding!!
    private val viewModel: CallsViewModel by viewModels {
        val ctx = requireContext().applicationContext
        val session = SessionManager(ctx)
        val scope = when {
            session.isAdmin || session.hasPermission("telecaller.calls.viewAll") -> "all"
            session.hasPermission("telecaller.calls.viewTeam") -> "team"
            else -> "own"
        }
        CallsViewModel.factory(CoreReviewSource(ctx), scope)
    }
    private var skeleton: ObjectAnimator? = null
    private val adapter = CallsAdapter { row ->
        row.call.callId?.let { pushDetail(CallDetailFragment.newInstance(it, row.leadId)) }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentCallsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val lm = LinearLayoutManager(requireContext())
        binding.callsList.layoutManager = lm
        binding.callsList.adapter = adapter
        binding.callsList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0 && lm.findLastVisibleItemPosition() >= adapter.itemCount - 5) viewModel.loadMore()
            }
        })
        binding.callsTabs.setTabs(CallsTab.entries.map { it.label }, viewModel.state.value.tab.ordinal) {
            viewModel.set(tab = CallsTab.entries[it])
        }
        binding.swipeCalls.setupPullToRefresh { viewModel.refresh() }
        renderRange(viewModel.state.value.range)
        if (viewModel.state.value.rows.isEmpty()) viewModel.set()
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.state.collect(::render) }
        }
    }

    private fun renderRange(selected: CallsRange) {
        ChoiceChips.fill(binding.callsRange, CallsRange.entries.map { it to it.label }, selected) {
            viewModel.set(range = it)
            renderRange(it)
        }
    }

    override fun onResume() {
        super.onResume()
        DialerChrome.apply(this)
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) DialerChrome.apply(this)
    }

    override fun onPause() {
        DialerChrome.restore(this)
        super.onPause()
    }

    override fun onDestroyView() {
        skeleton?.cancel(); skeleton = null
        _binding = null
        super.onDestroyView()
    }

    private fun render(s: CallsUiState) {
        val b = _binding ?: return
        if (!s.refreshing) b.swipeCalls.dismissRefresh()
        if (s.loading && s.rows.isEmpty()) {
            b.callsSkeleton.visibility = View.VISIBLE
            if (skeleton == null) skeleton = SkeletonLoader.show(b.callsSkeleton, count = 5)
            b.callsEmpty.visibility = View.GONE
            b.callsList.visibility = View.GONE
            return
        }
        skeleton?.cancel(); skeleton = null
        b.callsSkeleton.visibility = View.GONE
        b.callsSkeleton.alpha = 1f
        b.callsList.visibility = if (s.rows.isEmpty()) View.GONE else View.VISIBLE
        b.callsEmpty.visibility = if (s.rows.isEmpty()) View.VISIBLE else View.GONE
        if (s.rows.isEmpty()) {
            if (s.error != null) b.callsEmpty.setEmptyState(R.drawable.ic_home_empty_trips, "Couldn't load calls", s.error)
            else b.callsEmpty.setEmptyState(R.drawable.ic_home_empty_trips, "No calls", "No ${s.tab.label.lowercase()} calls in this range.")
        }
        adapter.submitList(s.rows)
    }
}

private class CallsAdapter(private val onOpen: (CallDetail) -> Unit) :
    ListAdapter<CallDetail, CallsAdapter.Holder>(object : DiffUtil.ItemCallback<CallDetail>() {
        override fun areItemsTheSame(a: CallDetail, b: CallDetail) = a.call.callId == b.call.callId
        override fun areContentsTheSame(a: CallDetail, b: CallDetail) = a == b
    }) {

    class Holder(val b: ItemWorkCallBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(ItemWorkCallBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val row = getItem(position)
        val b = holder.b
        val ctx = b.root.context
        val answered = CallTalkTime.isAnswered(row.call)
        b.ivWorkCallDirection.setBackgroundResource(if (answered) R.drawable.bg_call_round_soft_success else R.drawable.bg_badge_error)
        b.ivWorkCallDirection.setColorFilter(WorkChips.color(ctx, if (answered) R.attr.colorSuccess else R.attr.colorError))
        b.tvWorkCallTitle.text = listOfNotNull(
            row.clientName ?: row.phone?.let(MyWorkFormat::maskPhone) ?: "Unknown caller",
            row.call.callAt?.let(MyWorkFormat::clock),
        ).joinToString(" · ")
        b.tvWorkCallMeta.text = listOfNotNull(
            CallTalkTime.directionLabel(row.call), CallTalkTime.statusLabel(row.call), CallTalkTime.label(row.call), row.call.agentName,
        ).joinToString(" · ")
        val chips = buildList {
            row.decisionAction?.let { add(MyWorkFormat.Chip(it.replace('_', ' ').lowercase().replaceFirstChar(Char::titlecase), MyWorkFormat.Tone.INFO)) }
        }
        WorkChips.fill(b.workCallChips, chips)
        b.tvWorkCallSummary.visibility = if (row.summary.isNullOrBlank()) View.GONE else View.VISIBLE
        b.tvWorkCallSummary.text = row.summary
        b.btnWorkCallPlay.visibility = if (row.call.recordingUrl.isNullOrBlank()) View.GONE else View.VISIBLE
        b.btnWorkCallPlay.setOnClickListener { onOpen(row) }
        b.root.setOnClickListener { onOpen(row) }
    }
}
