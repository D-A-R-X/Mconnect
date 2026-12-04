package com.manjugroups.m_connect.ui.hr

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.manjugroups.m_connect.network.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class LeavesState(
    val casualLeft: Double = 0.0,
    val sickLeft: Double = 0.0,
    val earnedLeft: Double = 0.0,
    val casualTotal: Double = 0.0,
    val sickTotal: Double = 0.0,
    val earnedTotal: Double = 0.0,
    val myLeaves: List<LeaveData> = emptyList(),
    // pendingApprovals = the full "All Leaves" set for a leaves.viewAll /
    // super-admin caller; the caller's direct reports otherwise.
    // teamLeaves = the caller's direct reports only ("Team Leaves").
    val pendingApprovals: List<LeaveData> = emptyList(),
    val teamLeaves: List<LeaveData> = emptyList(),
    val leaveTypes: List<String> = listOf("casual", "sick", "earned"),
    val isLoading: Boolean = false,
    val isTeamLoading: Boolean = false,
    val isAllLoading: Boolean = false,
    val balanceLoaded: Boolean = false,
    // MMS-290: web-configured unpaid-leave limit; null = unlimited/unknown.
    val unpaidLimit: Double? = null,
    val unpaidRemaining: Double? = null,
    val isApplying: Boolean = false
)

class LeavesViewModel(private val api: ApiService = ApiService.create(),
    private val currentPeriod: () -> String = { HrApplicationDates.todayIso().take(7) }) : ViewModel() {
    private val mine = HrPagedFeed<LeaveData> { it.id }
    private val team = HrPagedFeed<LeaveData> { it.id }
    private val all = HrPagedFeed<LeaveData> { it.id }

    private var loadJob: Job? = null
    private var loadKey: List<Any?>? = null
    private var loadGeneration = 0
    private var ownerEpoch = 0L
    private var refreshLoaded: (() -> Unit)? = null
    private val mutatingIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private var cachedBalance: LeaveBalance? = null
    private var cachedPolicy: LeavePolicy? = null
    private val _uiState = MutableStateFlow(LeavesState())
    val uiState: StateFlow<LeavesState> = _uiState.asStateFlow()

    private val _event = MutableSharedFlow<HrUiEvent>()
    val event: SharedFlow<HrUiEvent> = _event.asSharedFlow()

    fun matchesViewer(token: String, staffId: String?) = loadKey?.firstOrNull() == token &&
        !staffId.isNullOrBlank() && loadKey?.getOrNull(8) == staffId && loadKey?.lastOrNull() == currentPeriod()

    fun load(
        bearerToken: String,
        canApprove: Boolean,
        fromDate: String? = null,
        toDate: String? = null,
        status: String? = null,
        leaveType: String? = null,
        staffId: String? = null,
        force: Boolean = false,
        canViewAll: Boolean = canApprove,
        selfStaffId: String? = null,
        effectiveAdmin: Boolean = false,
    ) {
        val period = currentPeriod()
        val key = listOf(bearerToken, canApprove, fromDate, toDate, status, leaveType, staffId, canViewAll, selfStaffId, effectiveAdmin, period)
        if (!force && key == loadKey && loadJob?.isActive == true && _uiState.value.isLoading) return
        val generation = ++loadGeneration
        loadJob?.cancel()
        if (loadKey?.firstOrNull() != bearerToken || loadKey?.getOrNull(8) != selfStaffId) {
            ownerEpoch++
            _uiState.value = LeavesState()
            cachedBalance = null
            cachedPolicy = null
        }
        if (loadKey?.lastOrNull() != period) {
            cachedBalance = null
            _uiState.value = _uiState.value.copy(balanceLoaded = false, unpaidLimit = null, unpaidRemaining = null)
        }
        loadKey = key
        refreshLoaded = { load(bearerToken, canApprove, fromDate, toDate, status, leaveType, staffId,
            force = true, canViewAll = canViewAll, selfStaffId = selfStaffId, effectiveAdmin = effectiveAdmin) }
        mine.configure { cursor ->
            val response = api.getMyLeaves(bearerToken, fromDate = fromDate, toDate = toDate,
                status = status, leaveType = leaveType, cursor = cursor, pageSize = 100)
            HrReadPage(response.success, response.leaves, response.nextCursor, response.hasMore)
        }
        team.configure { cursor ->
            val response = api.getPendingLeaveApprovals(bearerToken, teamOnly = true, scope = "direct",
                fromDate = fromDate, toDate = toDate, status = status, leaveType = leaveType,
                staffId = staffId, cursor = cursor, pageSize = 100)
            HrReadPage(response.success, response.leaves, response.nextCursor, response.hasMore)
        }
        all.configure { cursor ->
            val response = api.getPendingLeaveApprovals(bearerToken, scope = "direct",
                fromDate = fromDate, toDate = toDate, status = status, leaveType = leaveType,
                staffId = staffId, cursor = cursor, pageSize = 100)
            HrReadPage(response.success, response.leaves, response.nextCursor, response.hasMore)
        }
        _uiState.value = _uiState.value.copy(isLoading = true, isTeamLoading = true, isAllLoading = canViewAll,
            pendingApprovals = if (canViewAll) _uiState.value.pendingApprovals else emptyList())
        loadJob = viewModelScope.launch {
            launch {
                try {
                    val history = mine.loadNext()
                    if (generation == loadGeneration && history != null) {
                        _uiState.value = _uiState.value.copy(myLeaves = history)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (generation == loadGeneration) _event.emitOwned(HrApplicationError.message(error, "Leave")) { generation == loadGeneration }
                } finally {
                    if (generation == loadGeneration) _uiState.value = _uiState.value.copy(isLoading = false)
                }
            }
            launch {
                val response = hrRead { api.getLeaveBalance(bearerToken) }
                if (generation == loadGeneration && currentPeriod() == period && response?.success == true && response.balance != null) {
                    cachedBalance = response.balance
                    publishBalance()
                }
            }
            launch {
                val response = hrRead { api.getPolicy(bearerToken) }
                if (generation == loadGeneration && response?.success == true) {
                    cachedPolicy = response.policy?.leave
                    publishBalance()
                }
            }
            run {
                if (canViewAll) launch {
                    try {
                        val response = all.loadNext()
                        if (generation == loadGeneration && response != null) {
                            _uiState.value = _uiState.value.copy(pendingApprovals = response)
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        if (generation == loadGeneration) _event.emitOwned(HrApplicationError.message(error, "Leave")) { generation == loadGeneration }
                    } finally {
                        if (generation == loadGeneration) _uiState.value = _uiState.value.copy(isAllLoading = false)
                    }
                }
                launch {
                    try {
                        val response = team.loadNext()
                        if (generation == loadGeneration && response != null) {
                            _uiState.value = _uiState.value.copy(teamLeaves = response)
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) {
                        if (generation == loadGeneration) _event.emitOwned(HrApplicationError.message(error, "Leave")) { generation == loadGeneration }
                    } finally {
                        if (generation == loadGeneration) _uiState.value = _uiState.value.copy(isTeamLoading = false)
                    }
                }
            }
        }
    }

    fun loadNextPage(scope: Int) {
        val key = loadKey ?: return
        if (scope == 2 && key[7] != true) return
        val generation = loadGeneration
        val feed = when (scope) { 1 -> team; 2 -> all; else -> mine }
        viewModelScope.launch {
            try {
                val rows = feed.loadNext() ?: return@launch
                if (generation != loadGeneration) return@launch
                _uiState.value = when (scope) {
                    1 -> _uiState.value.copy(teamLeaves = rows)
                    2 -> _uiState.value.copy(pendingApprovals = rows)
                    else -> _uiState.value.copy(myLeaves = rows)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { if (generation == loadGeneration) _event.emitOwned(HrApplicationError.message(error, "Leave")) { generation == loadGeneration } }
        }
    }

    private fun publishBalance() {
        val b = cachedBalance
        val policy = cachedPolicy
        val types = mutableListOf<String>()
        if ((policy?.casualPerYear ?: 1) > 0) types.add("casual")
        if ((policy?.sickPerYear ?: 1) > 0) types.add("sick")
        if ((policy?.earnedPerYear ?: 1) > 0) types.add("earned")
        policy?.types?.forEach {
            if (it !in listOf("casual", "sick", "earned") && it !in types) types.add(it)
        }
        val casual = policy?.casualPerYear?.toDouble() ?: b?.casual ?: 0.0
        val sick = policy?.sickPerYear?.toDouble() ?: b?.sick ?: 0.0
        val earned = policy?.earnedPerYear?.toDouble() ?: b?.earned ?: 0.0
        _uiState.value = _uiState.value.copy(
            casualLeft = (casual - (b?.casualUsed ?: 0.0)).coerceAtLeast(0.0),
            sickLeft = (sick - (b?.sickUsed ?: 0.0)).coerceAtLeast(0.0),
            earnedLeft = (earned - (b?.earnedUsed ?: 0.0)).coerceAtLeast(0.0),
            casualTotal = casual, sickTotal = sick, earnedTotal = earned,
            balanceLoaded = b != null,
            unpaidLimit = b?.unpaidLimit,
            unpaidRemaining = b?.unpaidRemaining,
            leaveTypes = types.ifEmpty { listOf("casual", "sick", "earned") },
        )
    }

    fun applyLeave(bearerToken: String, type: String, from: String, to: String, reason: String, ownerIsCurrent: () -> Boolean) {
        val isCurrent = operationIsCurrent(bearerToken, ownerIsCurrent) ?: return
        if (_uiState.value.isApplying) return
        _uiState.value = _uiState.value.copy(isApplying = true)
        viewModelScope.launch {
            try {
                if (!isCurrent()) return@launch
                val resp = api.applyLeave(bearerToken, ApplyLeaveRequest(type, from, to, reason))
                if (!isCurrent()) return@launch
                if (resp.success) {
                    _event.emitOwned("Leave applied successfully!", isCurrent)
                    if (isCurrent()) refreshLoaded?.invoke()
                } else {
                    _event.emitOwned(resp.error ?: "Failed to apply leave", isCurrent)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (isCurrent()) _event.emitOwned(HrApplicationError.message(e, "Leave"), isCurrent)
            } finally {
                if (isCurrent()) _uiState.value = _uiState.value.copy(isApplying = false)
            }
        }
    }

    fun approveLeave(bearerToken: String, id: String, canApprove: Boolean, ownerIsCurrent: () -> Boolean) {
        val isCurrent = operationIsCurrent(bearerToken, ownerIsCurrent) ?: return
        if (!canMutate(bearerToken, id, cancel = false)) return
        if (!mutatingIds.add(id)) return
        viewModelScope.launch {
            try {
                if (!isCurrent() || !canMutate(bearerToken, id, cancel = false)) return@launch
                val resp = api.approveLeave(bearerToken, IdRequest(id))
                if (!isCurrent()) return@launch
                if (resp.success) {
                    _event.emitOwned("Leave decision saved", isCurrent)
                    if (isCurrent()) refreshLoaded?.invoke()
                } else {
                    _event.emitOwned(resp.error ?: "Failed to approve leave", isCurrent)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (isCurrent()) _event.emitOwned(e.message ?: "Network error", isCurrent)
            } finally { mutatingIds.remove(id) }
        }
    }

    fun rejectLeave(bearerToken: String, id: String, reason: String, canApprove: Boolean, ownerIsCurrent: () -> Boolean) {
        val isCurrent = operationIsCurrent(bearerToken, ownerIsCurrent) ?: return
        if (!canMutate(bearerToken, id, cancel = false)) return
        if (!mutatingIds.add(id)) return
        viewModelScope.launch {
            try {
                if (!isCurrent() || !canMutate(bearerToken, id, cancel = false)) return@launch
                val resp = api.rejectLeave(bearerToken, RejectRequest(id, reason))
                if (!isCurrent()) return@launch
                if (resp.success) {
                    _event.emitOwned("Leave rejected", isCurrent)
                    if (isCurrent()) refreshLoaded?.invoke()
                } else {
                    _event.emitOwned(resp.error ?: "Failed to reject leave", isCurrent)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (isCurrent()) _event.emitOwned(e.message ?: "Network error", isCurrent)
            } finally { mutatingIds.remove(id) }
        }
    }

    /**
     * Cancel one of the user's own pending leave requests. Hits
     * /api/hr/leaves/cancel with the row id; reloads on success so
     * the cancelled row disappears (or flips to a terminal state per
     * backend semantics). Mirrors PermissionsViewModel.cancelPermission.
     */
    /** Cancels on their way; the row stays listed until the reload. */

    fun cancelLeave(bearerToken: String, id: String, canApprove: Boolean, ownerIsCurrent: () -> Boolean) {
        val isCurrent = operationIsCurrent(bearerToken, ownerIsCurrent) ?: return
        if (!canMutate(bearerToken, id, cancel = true)) return
        // Same as permissions: a slow cancel left the row on screen and a
        // second cancel was refused ("only pending … can be cancelled").
        if (!mutatingIds.add(id)) return
        viewModelScope.launch {
            try {
                if (!isCurrent() || !canMutate(bearerToken, id, cancel = true)) return@launch
                val resp = api.cancelLeave(bearerToken, IdRequest(id))
                if (!isCurrent()) return@launch
                if (resp.success) {
                    _event.emitOwned("Leave request cancelled", isCurrent)
                    if (isCurrent()) refreshLoaded?.invoke()
                } else {
                    _event.emitOwned(resp.error ?: "Failed to cancel leave", isCurrent)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (isCurrent()) _event.emitOwned(e.message ?: "Network error", isCurrent)
            } finally {
                mutatingIds.remove(id)
            }
        }
    }

    /** Retain the original effective subject even when a session token is reused. */
    private fun operationIsCurrent(token: String, ownerIsCurrent: () -> Boolean): (() -> Boolean)? {
        val key = loadKey ?: return null
        val actor = key[8] as? String ?: return null
        val epoch = ownerEpoch
        if (key[0] != token || actor.isBlank() || !ownerIsCurrent()) return null
        return { ownerEpoch == epoch && loadKey?.getOrNull(0) == token &&
            loadKey?.getOrNull(8) == actor && ownerIsCurrent() }
    }

    private fun canMutate(token: String, id: String, cancel: Boolean): Boolean {
        val key = loadKey ?: return false
        if (key[0] != token) return false
        val actor = key[8] as? String
        val row = (_uiState.value.myLeaves + _uiState.value.teamLeaves + _uiState.value.pendingApprovals)
            .firstOrNull { it.id == id } ?: return false
        return if (cancel) LeaveRowAccess.canCancel(row, actor,
            HrApplicationDates.todayIso(zone = java.util.TimeZone.getTimeZone("Asia/Kolkata")))
        else LeaveRowAccess.canAct(row, actor, key[9] == true, key[1] == true)
    }
}
