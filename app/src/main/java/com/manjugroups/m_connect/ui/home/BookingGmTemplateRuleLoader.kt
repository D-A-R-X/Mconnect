package com.manjugroups.m_connect.ui.home

import android.util.Log
import com.manjugroups.m_connect.network.ApiService
import com.manjugroups.m_connect.network.BookingGmTemplateRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/**
 * Loads the booking GM template rule (GET /api/bookings/gm-template-rule) once
 * per screen and shares one request between the GM picker and the GM
 * auto-fill. It is one small read that the server caches.
 *
 * The result is null when the rule could not be loaded (offline, or a server
 * without the route yet). Callers then keep the old behaviour: every active
 * staff member in the GM picker and the GM auto-filled by designation. A
 * failed load is tried again the next time it is needed.
 *
 * Use it from the main thread only (lifecycle scopes).
 */
internal class BookingGmTemplateRuleLoader(
    private val api: ApiService,
    private val token: () -> String,
) {
    private var rule: BookingGmTemplateRule? = null
    private var request: Deferred<BookingGmTemplateRule?>? = null

    /** The rule if it has already loaded. */
    val cached: BookingGmTemplateRule? get() = rule

    /** Starts the load if needed, without waiting for it. */
    fun load(scope: CoroutineScope): Deferred<BookingGmTemplateRule?> {
        rule?.let { return CompletableDeferred(it) }
        request?.takeIf { it.isActive }?.let { return it }
        return scope.async {
            val loaded = try {
                api.getBookingGmTemplateRule(token()).takeIf { it.success }?.rule
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "booking GM template rule load failed", e)
                null
            }
            if (loaded != null) rule = loaded
            loaded
        }.also { request = it }
    }

    private companion object {
        const val TAG = "BookingGmTemplateRule"
    }
}
