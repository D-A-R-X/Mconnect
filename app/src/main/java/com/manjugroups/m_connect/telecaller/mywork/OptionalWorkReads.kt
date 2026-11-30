package com.manjugroups.m_connect.telecaller.mywork

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException
import java.io.IOException
import java.net.URI

data class WorkReadIdentity(val actor: String, val origin: String) {
    override fun toString() = "WorkReadIdentity(redacted)"
}
class CatalogueUnsupported : IOException("Standard options · older backend")

/** Only unsupported presentation is remembered, for this screen and identity. */
class OrganizationCatalogueSession(private val identity: () -> WorkReadIdentity?) {
    private var unsupported: WorkReadIdentity? = null
    private val mutex = Mutex()
    private var generation = 0L
    fun reset() { generation++; unsupported = null }
    suspend fun load(fetch: suspend () -> List<WorkOrgOption>): List<WorkOrgOption> {
        return mutex.withLock { loadLocked(fetch) }
    }
    private suspend fun loadLocked(fetch: suspend () -> List<WorkOrgOption>): List<WorkOrgOption> {
        val initiating = identity() ?: throw CancellationException("Session unavailable")
        val ticket = generation
        if (unsupported != initiating) unsupported = null
        if (unsupported == initiating) throw CatalogueUnsupported()
        try {
            val items = fetch()
            currentCoroutineContext().ensureActive()
            if (identity() != initiating || generation != ticket) throw CancellationException("Session changed")
            return items
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (identity() != initiating || generation != ticket) throw CancellationException("Session changed")
            if (e is CancellationException) throw e
            if (e is HttpException && e.code() == 404) {
                unsupported = initiating
                throw CatalogueUnsupported()
            }
            unsupported = null
            throw e
        }
    }
}

object OptionalWorkHttpPolicy {
    fun origin(raw: String): String? = runCatching {
        val uri = URI(raw)
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() || uri.rawUserInfo != null || (uri.port != -1 && uri.port !in 1..65535)) null
        else "https://${uri.host.lowercase()}:${if (uri.port == -1) 443 else uri.port}"
    }.getOrNull()
    const val CATALOGUE = "/api/mobile/telecaller/my-work/filter-options"
    fun expectedCatalogue404(method: String, url: String, authority: String, code: Int): Boolean = runCatching {
        val requestOrigin = origin(url)
        val authorityOrigin = origin(authority)
        method == "GET" && code == 404 && URI(url).rawPath == CATALOGUE &&
            requestOrigin != null && authorityOrigin != null && requestOrigin == authorityOrigin
    }.getOrDefault(false)
}
