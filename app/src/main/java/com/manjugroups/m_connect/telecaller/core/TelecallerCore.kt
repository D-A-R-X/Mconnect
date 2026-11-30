package com.manjugroups.m_connect.telecaller.core

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.network.TelecallerCoreClient as MmsCoreClient
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.util.UUID

/**
 * MMS wiring for the My Work / outcome screens (ported from Aivida Airix).
 * Airix has its own core client and bootstrap; MMS already talks to
 * telecaller-core through [MmsCoreClient] (session exchange, cached JWT, one
 * retry on unauthorized), so this is a thin typed facade over it:
 *
 * ```
 * TelecallerCore.client(context).call("mywork", "getMyMission", data)
 * ```
 */
object TelecallerCore {
    fun client(context: Context): TelecallerCoreClient = TelecallerCoreClient(context.applicationContext)
}

class TelecallerCoreClient internal constructor(private val context: Context) {

    private val gson = Gson()

    /**
     * Call `namespace/apiName` on core and return its `data`.
     *
     * For writes pass [idempotencyKey] (see [newIdempotencyKey]); it is sent as
     * `data.idempotencyKey`, which is where core's outcome saves read it.
     */
    suspend fun call(
        namespace: String,
        apiName: String,
        data: JsonObject = JsonObject(),
        idempotencyKey: String? = null,
        expectedSessionBearer: String? = null,
    ): JsonElement {
        val payload = data.deepCopy().apply {
            if (idempotencyKey != null) addProperty("idempotencyKey", idempotencyKey)
        }
        val bearer = SessionManager(context).token?.takeIf { it.isNotBlank() }?.let { "Bearer $it" }
            ?: throw TelecallerCoreException.SessionInvalid()
        // A read pinned to the initiating session cancels when the session changed
        // (sign-out / another staff), before and after the request.
        if (expectedSessionBearer != null && bearer != expectedSessionBearer) {
            throw CancellationException("Session changed before Telecaller request")
        }
        return try {
            MmsCoreClient.callElement(bearer, namespace, apiName, payload).also {
                if (expectedSessionBearer != null && currentBearer() != expectedSessionBearer) {
                    throw CancellationException("Session changed during Telecaller request")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: MmsCoreClient.CoreException) {
            throw map(e)
        } catch (e: IOException) {
            throw TelecallerCoreException.Transient("Check your connection and try again.", cause = e)
        }
    }

    /** [call] with a map for `data` (null values are left out). */
    suspend fun call(
        namespace: String,
        apiName: String,
        data: Map<String, Any?>,
        idempotencyKey: String? = null,
        expectedSessionBearer: String? = null,
    ): JsonElement {
        val tree = gson.toJsonTree(data.filterValues { it != null })
        val obj = if (tree.isJsonObject) tree.asJsonObject else JsonObject()
        return call(namespace, apiName, obj, idempotencyKey, expectedSessionBearer)
    }

    private fun currentBearer(): String? =
        SessionManager(context).token?.takeIf { it.isNotBlank() }?.let { "Bearer $it" }

    companion object {
        fun newIdempotencyKey(): String = UUID.randomUUID().toString()

        /** Core error envelope / HTTP status to the typed errors the screens expect. */
        internal fun map(e: MmsCoreClient.CoreException): TelecallerCoreException {
            val status = e.httpStatus
            val message = e.message.orEmpty()
            return when {
                status == 403 -> TelecallerCoreException.NoTelecallerAccess(message.takeIf { it.isNotBlank() })
                status == 503 -> TelecallerCoreException.NotConfigured()
                status == 401 || message.equals("unauthorized", ignoreCase = true) -> TelecallerCoreException.Unauthorized()
                status != null && status in 200..299 && message.isNotBlank() -> TelecallerCoreException.Core(message)
                status == 429 -> TelecallerCoreException.Transient("Too many requests. Please wait a moment and try again.", status)
                else -> TelecallerCoreException.Transient(
                    message.takeIf { it.isNotBlank() && !it.startsWith("Insights is unavailable") }
                        ?: "Telecaller is unavailable right now. Please try again.",
                    status,
                )
            }
        }
    }
}
