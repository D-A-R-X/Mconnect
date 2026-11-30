package com.manjugroups.m_connect.ui.telecaller.mywork

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.manjugroups.m_connect.telecaller.core.TelecallerCoreException
import com.manjugroups.m_connect.telecaller.mywork.LeadTimelineData
import com.manjugroups.m_connect.telecaller.mywork.LeadVerificationController
import com.manjugroups.m_connect.telecaller.mywork.LeadWorkspaceSection
import com.manjugroups.m_connect.telecaller.mywork.MyWorkSource
import com.manjugroups.m_connect.telecaller.mywork.WorkSessionIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class MyWorkLeadUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val data: LeadTimelineData? = null,
    /** Core answered null: lead gone or outside the viewer's telecaller read access. */
    val notFound: Boolean = false,
    val error: String? = null,
    val requiresReopen: Boolean = false,
)

/**
 * The customer workspace behind a My Work row (ported from Airix AX-295):
 * sections Summary / Profile / Calls / Call verification / History, polled
 * every 15 s while visible like the web. Call verification is one explicit
 * read (leads/getCallVerificationById) when its section is opened.
 *
 * MMS: Profile is read-only (no Airix safe-save editor) and History has no
 * field-visit read (Airix AX-316, not in MMS core).
 */
class MyWorkLeadViewModel(
    private val source: MyWorkSource,
    private val leadId: String,
) : ViewModel() {

    private val _state = MutableStateFlow(MyWorkLeadUiState())
    val state: StateFlow<MyWorkLeadUiState> = _state.asStateFlow()
    private var job: Job? = null
    private var identity: WorkSessionIdentity? = null
    private var generation = 0L
    private var originalOwner: WorkSessionIdentity? = null
    private var retired = false
    var section: LeadWorkspaceSection = LeadWorkspaceSection.SUMMARY
        private set
    val verification = LeadVerificationController(source, leadId, viewModelScope) {
        !retired && !_state.value.notFound && (!source.requiresSessionBinding() || source.sessionIdentity() != null)
    }

    fun selectSection(next: LeadWorkspaceSection) {
        if (!canUsePane()) return
        section = next
        if (next == LeadWorkspaceSection.VERIFICATION) verification.activate() else verification.deactivate()
    }

    fun pauseSection() { verification.deactivate() }

    /** Own only this pane's requests; no primary logout or call effects. */
    fun bindSession() {
        if (!source.requiresSessionBinding()) return
        val next = source.sessionIdentity()
        if (next == identity) return
        val sameOwner = identity?.sameOwner(next) == true
        if (originalOwner != null && !originalOwner!!.sameOwner(next)) retired = true
        if (originalOwner == null && next != null) originalOwner = next
        generation++
        job?.cancel()
        job = null
        identity = next
        _state.value = if (retired) MyWorkLeadUiState(loading = false, requiresReopen = true,
            error = "Account changed. Open this customer again from My Work.")
        else if (sameOwner) _state.value.copy(loading = false, refreshing = false, error = null)
        else MyWorkLeadUiState(loading = next != null)
        verification.sessionChanged()
    }

    fun canUsePane(): Boolean {
        bindSession()
        return !retired && !_state.value.notFound && (!source.requiresSessionBinding() || identity != null)
    }

    private fun current(receipt: Long, actor: WorkSessionIdentity?) =
        !retired && receipt == generation && (!source.requiresSessionBinding() || (actor != null && source.sessionIdentity() == actor))

    fun load(userInitiated: Boolean = false) {
        bindSession()
        if (retired) return
        val actor = identity
        if (source.requiresSessionBinding() && actor == null) return
        if (job?.isActive == true && !userInitiated) return
        job?.cancel()
        val receipt = ++generation
        val boundSource = source.forSession(actor)
        _state.update { it.copy(refreshing = userInitiated, loading = it.data == null) }
        job = viewModelScope.launch {
            try {
                val data = boundSource.timeline(leadId)
                if (!current(receipt, actor)) { bindSession(); return@launch }
                _state.update {
                    it.copy(
                        loading = false,
                        refreshing = false,
                        data = data,
                        notFound = data == null,
                        error = null,
                    )
                }
                if (data == null) verification.sessionChanged()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!current(receipt, actor)) { bindSession(); return@launch }
                val forbidden = e is TelecallerCoreException.NoTelecallerAccess ||
                    (e is TelecallerCoreException.Core && e.coreMessage.startsWith("FORBIDDEN"))
                val message = if (e is TelecallerCoreException) e.message else "Could not load this customer. Check your connection."
                _state.update { it.copy(loading = false, refreshing = false, data = if (forbidden) null else it.data, notFound = forbidden, error = message) }
                if (forbidden) verification.sessionChanged()
            }
        }
    }

    companion object {
        const val POLL_MS = 15_000L

        fun factory(source: MyWorkSource, leadId: String) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = MyWorkLeadViewModel(source, leadId) as T
        }
    }
}
