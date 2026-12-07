package com.manjugroups.m_connect.ui.common

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Tells the screens that list visits that a site visit's outcome was just
 * saved, so they can show a skeleton on that card and reload it.
 *
 * Without it, Home and the Site Visits list kept the old status ("In
 * progress", "On Counselling") after an outcome was saved: going back only
 * re-shows their kept views, it does not reload them.
 *
 * Screens that are not open miss the signal, which is fine: they load fresh
 * data when they open.
 */
object VisitRefreshSignal {

    private val saved = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** Visit ids whose outcome was just saved. */
    val outcomeSaved: SharedFlow<String> = saved.asSharedFlow()

    fun outcomeSaved(visitId: String?) {
        val id = visitId?.trim().orEmpty()
        if (id.isNotEmpty()) saved.tryEmit(id)
    }
}
