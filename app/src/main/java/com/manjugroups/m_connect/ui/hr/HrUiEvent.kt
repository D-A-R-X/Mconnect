package com.manjugroups.m_connect.ui.hr

import kotlinx.coroutines.flow.MutableSharedFlow

/** In-memory notice whose owner must still match at the actual UI delivery. */
class HrUiEvent internal constructor(
    private val message: String,
    private val isCurrent: () -> Boolean,
) {
    fun deliver(consumer: (String) -> Unit) {
        if (isCurrent()) consumer(message)
    }
    override fun toString() = "HrUiEvent(redacted)"
}

internal suspend fun MutableSharedFlow<HrUiEvent>.emitOwned(message: String, isCurrent: () -> Boolean) {
    if (isCurrent()) emit(HrUiEvent(message, isCurrent))
}
