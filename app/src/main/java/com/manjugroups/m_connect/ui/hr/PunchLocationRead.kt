package com.manjugroups.m_connect.ui.hr

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The order attendance screens get a location in, with the Clock-In Area's
 * thirty-second rule ([PunchFixFreshness]):
 * 1. a device fix from the last 30 s, straight away (no GPS wait);
 * 2. otherwise a fresh fix, one attempt per entry of `attemptsMs`; a fix the
 *    device got meanwhile also counts after each attempt;
 * 3. otherwise null. An older last-known fix (for example from home last
 *    night) is never sent as the current location.
 */
internal object PunchLocationPolicy {
    suspend fun <T : Any> pick(
        attemptsMs: List<Long>,
        recent: suspend () -> T?,
        fresh: suspend (timeoutMs: Long) -> T?,
        usable: (T) -> Boolean,
    ): T? {
        recent()?.takeIf(usable)?.let { return it }
        for (timeoutMs in attemptsMs) {
            val fix = fresh(timeoutMs)?.takeIf(usable) ?: recent()?.takeIf(usable)
            if (fix != null) return fix
        }
        return null
    }
}

internal object PunchLocationReader {
    /** [PunchLocationPolicy] on the fused provider. Never throws except on cancellation. */
    @SuppressLint("MissingPermission")
    suspend fun read(context: Context, attemptsMs: List<Long>): Location? {
        val client = try {
            LocationServices.getFusedLocationProviderClient(context)
        } catch (_: Exception) {
            return null
        }
        return PunchLocationPolicy.pick(
            attemptsMs = attemptsMs,
            recent = { quiet { withTimeoutOrNull(500L) { client.lastLocation.await() } } },
            fresh = { timeoutMs ->
                val cts = CancellationTokenSource()
                try {
                    quiet {
                        withTimeoutOrNull(timeoutMs) {
                            client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, cts.token).await()
                        }
                    }
                } finally {
                    // Stop the GPS request once nobody is waiting for it.
                    cts.cancel()
                }
            },
            usable = {
                PunchFixFreshness.isUsable(it.latitude, it.longitude, it.time, System.currentTimeMillis())
            },
        )
    }

    private suspend fun <T> quiet(block: suspend () -> T?): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        null
    } catch (_: Exception) {
        null
    }
}
