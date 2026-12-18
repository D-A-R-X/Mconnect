package com.manjugroups.m_connect.ui.telecaller.mywork

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.manjugroups.m_connect.telecaller.core.TelecallerCoreException
import com.manjugroups.m_connect.telecaller.mywork.MissionItem
import com.manjugroups.m_connect.telecaller.mywork.MissionPage
import com.manjugroups.m_connect.telecaller.mywork.MyWorkCache
import com.manjugroups.m_connect.telecaller.mywork.MyWorkFormat
import com.manjugroups.m_connect.telecaller.mywork.MyWorkSource
import com.manjugroups.m_connect.telecaller.mywork.WorkFilters
import com.manjugroups.m_connect.telecaller.mywork.WorkQueue
import com.manjugroups.m_connect.telecaller.mywork.WorkStaffOption
import com.manjugroups.m_connect.telecaller.mywork.WorkStage
import com.manjugroups.m_connect.telecaller.mywork.WorkSessionChange
import com.manjugroups.m_connect.telecaller.mywork.WorkSessionIdentity
import com.manjugroups.m_connect.telecaller.outcome.NotConnected
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class MyWorkUiState(
    val filters: WorkFilters = WorkFilters(),
    /** Counters of the latest page (tabs, work types, progress). */
    val counts: MissionPage? = null,
    val items: List<MissionItem> = emptyList(),
    val loadedPages: Int = 0,
    val totalPages: Int = 0,
    /** First load with nothing on screen: show the skeleton. */
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val loadingMore: Boolean = false,
    val error: String? = null,
    /** Core refused My Work for this staff member (no viewOwn). */
    val noAccess: Boolean = false,
    /** The list on screen is the saved copy; the live read hasn't answered yet / failed. */
    val fromCache: Boolean = false,
    val searchQuery: String = "",
    /** Non-null while searching (≥ 2 chars): results replace the list, tabs hide. */
    val searchResults: List<MissionItem>? = null,
    val searching: Boolean = false,
    val nowMs: Long = 0,
    /** AX-237: "Call not connected" card after an unanswered call from My Work. */
    val notConnected: NotConnected.QuickResult? = null,
    /** AX-243: today's calls / follow-ups (dashboard/overview). */
    val day: com.manjugroups.m_connect.telecaller.dashboard.DayStats? = null,
) {
    val hasMore: Boolean get() = searchResults == null && loadedPages in 1 until totalPages
    val isSearching: Boolean get() = searchResults != null || searching
    val visibleItems: List<MissionItem> get() = searchResults ?: items
}

/**
 * AX-235: My Work state. Mirrors the web page: one `getMyMission` read per
 * page (30 rows) with counts on every reply, a 30 s poll while visible,
 * refresh after a call ends (0 / 5 / 15 s), search across all dates.
 */
class MyWorkViewModel(
    private val source: MyWorkSource,
    private val cache: MyWorkCache = MyWorkCache.NONE,
    private val clock: () -> Long = System::currentTimeMillis,
) : ViewModel() {

    private val _state = MutableStateFlow(MyWorkUiState(nowMs = clock()))
    val state: StateFlow<MyWorkUiState> = _state.asStateFlow()

    /** AX-276: one-off notices (e.g. the telecaller pick was reset by core). */
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    /** Bumped on every filter change so replies for an old view are dropped. */
    private var generation = 0
    private var loadJob: Job? = null
    private var searchJob: Job? = null
    private var started = false
    private var sessionBound = false
    private var boundSession: WorkSessionIdentity? = null
    private var sessionEpoch = 0L
    private var searchGeneration = 0L
    private var dayGeneration = 0L
    private var afterCallGeneration = 0L
    private data class SessionReceipt(val identity: WorkSessionIdentity?, val epoch: Long)

    /** Binding never starts work. The host decides whether it is actually visible. */
    fun bindSession(): WorkSessionChange {
        val next = source.sessionIdentity()
        if (sessionBound && next == boundSession) return WorkSessionChange.UNCHANGED
        if (!sessionBound && next == null && !source.requiresSessionBinding()) {
            sessionBound = true
            return WorkSessionChange.UNCHANGED // session-neutral fixture source only
        }
        val renewed = sessionBound && next != null && next.sameOwner(boundSession)
        sessionBound = true
        boundSession = next
        sessionEpoch++
        generation++; searchGeneration++; dayGeneration++; afterCallGeneration++
        loadJob?.cancel(); searchJob?.cancel(); dayJob?.cancel(); afterCallJob?.cancel(); countsJob?.cancel()
        loadJob = null; searchJob = null; dayJob = null; afterCallJob = null; countsJob = null
        staffDirectory = null; directory = null; organizationSession.reset(); dayLoadedAt = 0L
        if (renewed) {
            // Same staff and trusted host: keep painted work, filters, scroll and activation.
            _state.update { it.copy(loading = false, refreshing = false, loadingMore = false, searching = false) }
            return WorkSessionChange.RENEWED
        }
        started = false
        unanswered = null
        _state.value = MyWorkUiState(nowMs = clock())
        return WorkSessionChange.OWNER_CHANGED
    }

    private fun sessionReceipt(): SessionReceipt? {
        bindSession()
        if (source.requiresSessionBinding() && boundSession == null) return null
        return SessionReceipt(boundSession, sessionEpoch)
    }

    private fun current(receipt: SessionReceipt): Boolean {
        if (receipt.epoch != sessionEpoch || receipt.identity != boundSession) return false
        if (source.sessionIdentity() != boundSession) { bindSession(); return false }
        return !source.requiresSessionBinding() || boundSession != null
    }
    private fun scopedSource(receipt: SessionReceipt): MyWorkSource {
        if (!current(receipt)) throw CancellationException("Session changed")
        return source.forSession(receipt.identity)
    }

    fun start() {
        if (sessionReceipt() == null) return
        if (started) return
        started = true
        reload(reset = true)
        maybeLoadDay(force = true)
    }

    override fun onCleared() {
        sessionEpoch++; generation++; searchGeneration++; dayGeneration++; afterCallGeneration++
        organizationSession.reset()
        super.onCleared()
    }

    fun setStage(stage: WorkStage) = updateFilters { it.copy(stage = stage) }

    fun setQueue(queue: WorkQueue) {
        if (sessionReceipt() == null) return
        if (queue == _state.value.filters.queue) return
        // The web jumps to the first stage that has work for the new type.
        val counts = _state.value.counts
        val stage = counts?.let { MyWorkFormat.firstNonEmptyStage(queue, it, _state.value.filters.stage) }
        updateFilters { it.copy(queue = queue, stage = stage ?: it.stage) }
    }

    fun setFilters(filters: WorkFilters) = updateFilters { filters }

    fun resetFilters() = updateFilters { MyWorkFormat.clearAll(it) }

    /** AX-276: a chip's x — that one filter back on its default. */
    fun clearFilter(key: MyWorkFormat.FilterKey) = updateFilters { MyWorkFormat.clear(it, key) }

    /** Directory answer for this ViewModel's life (the session); null until a live read succeeds. */
    private var staffDirectory: List<WorkStaffOption>? = null
    private var directory: com.manjugroups.m_connect.telecaller.mywork.WorkStaffDirectory? = null
    private val organizationSession = com.manjugroups.m_connect.telecaller.mywork.OrganizationCatalogueSession { source.optionalReadIdentity() }

    suspend fun filterDirectory(): com.manjugroups.m_connect.telecaller.mywork.WorkStaffDirectory? {
        val session = sessionReceipt() ?: throw CancellationException("Session unavailable")
        if (!current(session)) throw CancellationException("Session changed")
        val result = try { scopedSource(session).staffDirectory() } catch (e: Exception) {
            if (!current(session)) throw CancellationException("Session changed")
            throw e
        }
        if (!current(session)) throw CancellationException("Session changed")
        return result?.also { directory = it }
    }

    suspend fun organizationTypes(): List<com.manjugroups.m_connect.telecaller.mywork.WorkOrgOption> {
        val session = sessionReceipt() ?: throw CancellationException("Session unavailable")
        if (!current(session)) throw CancellationException("Session changed")
        val result = try { organizationSession.load { scopedSource(session).organizationTypes() } } catch (e: Exception) {
            if (!current(session)) throw CancellationException("Session changed")
            throw e
        }
        if (!current(session)) throw CancellationException("Session changed")
        return result
    }

    /**
     * AX-276: the telecallers this viewer may pick, read lazily when the
     * filters sheet opens. Core decides the list (scope); on failure the
     * staffOptions of the last getMyMission reply (if any) are used.
     */
    suspend fun staffOptions(): List<WorkStaffOption> {
        val session = sessionReceipt() ?: throw CancellationException("Session unavailable")
        staffDirectory?.let { return it }
        val live = try {
            scopedSource(session).staffDirectory()?.staffOptions
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (!current(session)) throw CancellationException("Session changed")
        if (!live.isNullOrEmpty()) staffDirectory = live
        return MyWorkFormat.staffPickerOptions(live, _state.value.counts?.staffOptions.orEmpty())
    }

    /**
     * AX-276: core ignored the picked telecaller (`selectionAdjusted`): put
     * the picker back on "All telecallers", say so once, and reload that view.
     * Returns true when the reply was dropped for the reset.
     */
    private fun resetAdjustedSelection(filters: WorkFilters, page: MissionPage): Boolean {
        val reset = MyWorkFormat.afterSelectionAdjusted(filters, page) ?: return false
        if (_state.value.filters != filters) return false
        _notices.tryEmit(SELECTION_ADJUSTED_NOTICE)
        updateFilters { reset }
        return true
    }

    private fun updateFilters(change: (WorkFilters) -> WorkFilters) {
        if (sessionReceipt() == null) return
        val prev = _state.value.filters
        val next = change(prev)
        if (next == prev) return
        _state.update { it.copy(filters = next) }
        reload(reset = true)
        // AX-276: search is narrowed by telecaller / org type only; re-run it when those change.
        val scopeChanged = next.selectedStaffId != prev.selectedStaffId || next.organizationType != prev.organizationType
        if (scopeChanged && _state.value.searchQuery.trim().length >= 2) runSearch(_state.value.searchQuery, debounce = false)
    }

    private var dayLoadedAt = 0L
    private var dayJob: Job? = null

    /** web dashboard polls every 60 s; ride on the My Work refreshes. */
    private fun maybeLoadDay(force: Boolean) {
        val session = sessionReceipt() ?: return
        val now = clock()
        if (!force && now - dayLoadedAt < DAY_POLL_MS) return
        if (dayJob?.isActive == true) return
        dayLoadedAt = now
        val gen = ++dayGeneration
        dayJob = viewModelScope.launch {
            if (!current(session) || gen != dayGeneration) return@launch
            val stats = try { scopedSource(session).dayStats(now) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
            if (current(session) && gen == dayGeneration && stats != null) _state.update { it.copy(day = stats) }
        }
    }

    /** Pull to refresh, the poll, and the after-call refresh. Keeps what's on screen. */
    fun refresh(userInitiated: Boolean = false) {
        if (sessionReceipt() == null) return
        if (userInitiated) organizationSession.reset()
        maybeLoadDay(force = userInitiated)
        if (loadJob?.isActive == true && !userInitiated) return
        reload(reset = false, userInitiated = userInitiated)
        if (_state.value.searchQuery.trim().length >= 2) runSearch(_state.value.searchQuery, debounce = false)
    }

    private var countsJob: Job? = null

    /** Lightweight counter refresh (`mywork/getMyMission` with `countsOnly: true`). */
    fun refreshCounts() {
        val session = sessionReceipt() ?: return
        if (countsJob?.isActive == true || loadJob?.isActive == true) return
        val filters = _state.value.filters
        val gen = generation
        countsJob = viewModelScope.launch {
            val now = clock()
            val page = try {
                scopedSource(session).missionCounts(filters, now)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@launch
            }
            if (!current(session) || gen != generation) return@launch
            if (resetAdjustedSelection(filters, page)) return@launch
            _state.update { it.copy(counts = page, nowMs = now) }
        }
    }

    fun loadMore() {
        val session = sessionReceipt() ?: return
        val s = _state.value
        if (!s.hasMore || s.loadingMore || loadJob?.isActive == true) return
        val gen = generation
        val nextPage = s.loadedPages + 1
        _state.update { it.copy(loadingMore = true) }
        loadJob = viewModelScope.launch {
            val now = clock()
            try {
                if (!current(session) || gen != generation) return@launch
                val page = scopedSource(session).mission(s.filters, nextPage, now)
                if (!current(session) || gen != generation) return@launch
                if (resetAdjustedSelection(s.filters, page)) return@launch
                _state.update { cur ->
                    val seen = cur.items.mapTo(HashSet()) { it.id }
                    cur.copy(
                        items = cur.items + page.items.filter { it.id !in seen },
                        loadedPages = nextPage,
                        totalPages = page.totalPages,
                        counts = page,
                        loadingMore = false,
                        nowMs = now,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current(session) && gen == generation) _state.update { it.copy(loadingMore = false, error = messageOf(e)) }
            }
        }
    }

    private fun reload(reset: Boolean, userInitiated: Boolean = false) {
        val session = sessionReceipt() ?: return
        val filters = _state.value.filters
        generation++
        loadJob?.cancel()
        val gen = generation
        val requestCache = cache.snapshot(session.identity) { current(session) && gen == generation }
        if (reset) {
            val cached = requestCache.load(viewKey(filters))
            if (!current(session) || gen != generation) return
            _state.update {
                it.copy(
                    items = cached?.items.orEmpty(),
                    counts = cached ?: it.counts,
                    loadedPages = if (cached != null) 1 else 0,
                    totalPages = cached?.totalPages ?: 0,
                    loading = cached == null,
                    fromCache = cached != null,
                    error = null,
                    loadingMore = false,
                )
            }
        } else {
            _state.update { it.copy(refreshing = userInitiated) }
        }
        val pages = if (reset) 1 else _state.value.loadedPages.coerceAtLeast(1)
        loadJob = viewModelScope.launch {
            val now = clock()
            try {
                val collected = ArrayList<MissionItem>()
                var last: MissionPage? = null
                for (p in 1..pages) {
                    if (!current(session) || gen != generation) return@launch
                    val page = scopedSource(session).mission(filters, p, now)
                    if (!current(session) || gen != generation) return@launch
                    // AX-276: an adjusted reply is not this view's data; reset instead of showing / caching it.
                    if (resetAdjustedSelection(filters, page)) return@launch
                    if (p == 1) requestCache.save(viewKey(filters), page)
                    val seen = collected.mapTo(HashSet()) { it.id }
                    collected += page.items.filter { it.id !in seen }
                    last = page
                    if (p >= page.totalPages) break
                }
                val page = last ?: MissionPage()
                if (!current(session) || gen != generation) return@launch
                _state.update {
                    it.copy(
                        items = collected,
                        counts = page,
                        loadedPages = pages.coerceAtMost(page.totalPages.coerceAtLeast(1)),
                        totalPages = page.totalPages,
                        loading = false,
                        refreshing = false,
                        fromCache = false,
                        error = null,
                        noAccess = false,
                        nowMs = now,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!current(session) || gen != generation) return@launch
                val forbidden = e is TelecallerCoreException.NoTelecallerAccess ||
                    (e is TelecallerCoreException.Core && e.coreMessage.startsWith("FORBIDDEN"))
                _state.update {
                    it.copy(loading = false, refreshing = false, error = messageOf(e), noAccess = forbidden)
                }
            }
        }
    }

    fun setSearch(query: String) {
        if (sessionReceipt() == null) return
        if (query == _state.value.searchQuery) return
        _state.update { it.copy(searchQuery = query) }
        if (query.trim().length < 2) {
            searchGeneration++
            searchJob?.cancel()
            _state.update { it.copy(searchResults = null, searching = false) }
            return
        }
        runSearch(query, debounce = true)
    }

    private fun runSearch(query: String, debounce: Boolean) {
        val session = sessionReceipt() ?: return
        val filters = _state.value.filters
        val gen = ++searchGeneration
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            if (debounce) delay(SEARCH_DEBOUNCE_MS)
            if (!current(session) || gen != searchGeneration) return@launch
            _state.update { it.copy(searching = true) }
            val now = clock()
            try {
                val rows = scopedSource(session).search(query, now, filters)
                if (!current(session) || gen != searchGeneration || _state.value.searchQuery != query) return@launch
                _state.update { it.copy(searchResults = rows, searching = false, nowMs = now) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current(session) && gen == searchGeneration && _state.value.searchQuery == query) {
                    _state.update { it.copy(searching = false, searchResults = it.searchResults ?: emptyList(), error = messageOf(e)) }
                }
            }
        }
    }

    fun clearError() = _state.update { it.copy(error = null) }

    private data class UnansweredCall(val leadId: String?, val phone: String?, val startedAt: Long, val endedAt: Long)
    private var unanswered: UnansweredCall? = null
    private var afterCallJob: Job? = null

    fun cancelAfterCallRefresh() { afterCallGeneration++; afterCallJob?.cancel(); afterCallJob = null }

    /**
     * web use-refresh-on-call-end: refetch at 0, 5 and 15 s after a call ends.
     * For an outbound call that never connected, also look the customer up
     * (searchMyMission by phone) for the not-connected card (AX-159/174).
     */
    fun onCallEnded(notConnectedLeadId: String? = null, notConnectedPhone: String? = null, startedAt: Long = 0L) {
        val session = sessionReceipt() ?: return
        unanswered = if (notConnectedLeadId != null || notConnectedPhone != null) {
            UnansweredCall(notConnectedLeadId, notConnectedPhone, startedAt, clock())
        } else {
            null
        }
        _state.update { it.copy(notConnected = null) }
        afterCallJob?.cancel()
        val gen = ++afterCallGeneration
        afterCallJob = viewModelScope.launch {
            var waited = 0L
            for (at in AFTER_CALL_REFRESH_MS) {
                delay(at - waited)
                waited = at
                if (!current(session) || gen != afterCallGeneration) return@launch
                refresh()
                lookUpNotConnected(session, gen)
            }
        }
    }

    private suspend fun lookUpNotConnected(session: SessionReceipt, gen: Long) {
        if (!current(session) || gen != afterCallGeneration) return
        val call = unanswered ?: return
        if (_state.value.notConnected != null) return
        val query = call.phone?.filter { it.isDigit() }?.takeLast(10)?.takeIf { it.length == 10 } ?: return
        val rows = try {
            scopedSource(session).search(query, call.endedAt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return
        }
        if (!current(session) || gen != afterCallGeneration) return
        val quick = NotConnected.quickResult(rows + _state.value.items, call.leadId, call.phone, call.startedAt) ?: return
        if (unanswered == call) _state.update { it.copy(notConnected = quick) }
    }

    fun dismissNotConnected() {
        unanswered = null
        _state.update { it.copy(notConnected = null) }
    }

    private fun messageOf(e: Exception): String = when (e) {
        is TelecallerCoreException.Core ->
            if (e.coreMessage.startsWith("FORBIDDEN")) "You don't have access to My Work." else (e.message ?: "Something went wrong")
        is TelecallerCoreException -> e.message ?: "Something went wrong"
        else -> "Could not load My Work. Check your connection."
    }

    companion object {
        const val POLL_MS = 30_000L
        const val DAY_POLL_MS = 60_000L
        const val SEARCH_DEBOUNCE_MS = 300L
        val AFTER_CALL_REFRESH_MS = listOf(0L, 5_000L, 15_000L)
        const val SELECTION_ADJUSTED_NOTICE = "Showing your team's queue"

        /**
         * Cache key per view. AX-276: telecaller / org type are appended only
         * when set, so the default view keeps its existing key (and saved copy).
         */
        fun viewKey(f: WorkFilters): String {
            val base = listOf(
                f.stage.wire, f.queue.wire, f.datePreset.name, f.customStart, f.customEnd, f.sort.wire, f.leadStatus, f.outcome,
            ).joinToString("_") { it ?: "" }
            val scoped = listOfNotNull(
                f.selectedStaffId?.let { "staff-$it" },
                MyWorkFormat.orgTypeParam(f.organizationType)?.let { "org-$it" },
            )
            return if (scoped.isEmpty()) base else (listOf(base) + scoped).joinToString("_")
        }

        fun factory(source: MyWorkSource, cache: MyWorkCache) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = MyWorkViewModel(source, cache) as T
        }
    }
}
