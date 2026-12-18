package com.manjugroups.m_connect.ui.telecaller.review

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.manjugroups.m_connect.telecaller.core.TelecallerCoreException
import com.manjugroups.m_connect.telecaller.review.CallDetail
import com.manjugroups.m_connect.telecaller.review.ReviewSource
import com.manjugroups.m_connect.telecaller.review.TranscriptData
import com.manjugroups.m_connect.telecaller.review.TranscriptSpeakers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class CallDetailUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val detail: CallDetail? = null,
    val transcript: TranscriptData? = null,
    val notFound: Boolean = false,
    val error: String? = null,
    val busy: Boolean = false,
)

class CallDetailViewModel(
    private val source: ReviewSource,
    private val callId: String,
    private val leadId: String?,
) : ViewModel() {

    private val _state = MutableStateFlow(CallDetailUiState())
    val state: StateFlow<CallDetailUiState> = _state.asStateFlow()
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    fun load(userInitiated: Boolean = false) {
        _state.update { it.copy(refreshing = userInitiated, loading = it.detail == null) }
        viewModelScope.launch {
            try {
                val detail = async { source.call(callId) }
                val transcript = async { runCatching { source.transcript(callId) }.getOrNull() }
                val d = detail.await()
                val t = transcript.await()
                _state.update {
                    it.copy(
                        loading = false, refreshing = false,
                        detail = d ?: it.detail, transcript = t ?: it.transcript,
                        notFound = d == null && it.detail == null, error = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, refreshing = false, error = message(e)) }
            }
        }
    }

    fun swapSpeakers() {
        val t = _state.value.transcript ?: return
        val transcriptId = t.id ?: return
        val next = TranscriptSpeakers.swappedAgentSpeakerId(t) ?: return
        runBusy {
            source.setAgentSpeaker(transcriptId, next)
            _state.update { it.copy(transcript = t.copy(agentSpeakerId = next)) }
            _messages.tryEmit("Speakers swapped")
        }
    }

    fun rerun() {
        val lead = leadId ?: _state.value.detail?.leadId ?: return
        runBusy {
            val stage = source.rerun(lead, callId)
            _messages.tryEmit(
                if (stage == "analysis") "AI analysis re-queued — transcript reused" else "Transcription re-queued",
            )
            load()
        }
    }

    private fun runBusy(block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.tryEmit(message(e))
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun message(e: Exception) = if (e is TelecallerCoreException) e.message ?: "Something went wrong"
    else "Could not load this call. Check your connection."

    companion object {
        fun factory(source: ReviewSource, callId: String, leadId: String?) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = CallDetailViewModel(source, callId, leadId) as T
        }
    }
}
