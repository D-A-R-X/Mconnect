package com.manjugroups.m_connect.telecaller.mywork

import com.google.gson.JsonElement
import kotlinx.coroutines.CancellationException
import java.net.URI

/** In-memory receipt only. Never serialise credentials or include them in diagnostics. */
class MyWorkReadActor private constructor(
    val staffId: String,
    val apiOrigin: String,
    private val bearer: String,
) {
    internal fun authorization(): String = bearer
    fun matches(other: MyWorkReadActor?): Boolean = other != null &&
        staffId == other.staffId && apiOrigin == other.apiOrigin && bearer == other.bearer
    override fun toString(): String = "MyWorkReadActor(redacted)"

    companion object {
        fun capture(staffId: String?, bearer: String?, apiBase: String): MyWorkReadActor? {
            if (staffId.isNullOrBlank() || bearer.isNullOrBlank() || bearer.removePrefix("Bearer ").isBlank()) return null
            val url = runCatching { URI(apiBase) }.getOrNull() ?: return null
            if (url.scheme != "https" || url.host.isNullOrBlank() || url.userInfo != null ||
                url.rawQuery != null || url.rawFragment != null || url.rawPath !in listOf("", "/")) return null
            val port = if (url.port == -1 || url.port == 443) "" else ":${url.port}"
            return MyWorkReadActor(staffId, "https://${url.host.lowercase(java.util.Locale.ROOT)}$port", bearer)
        }
    }
}

/** Only registered read operations; no claim, assignment, outcome or call effects. */
class MyWorkReadSource(
    private val currentActor: () -> MyWorkReadActor?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val request: suspend (String, String, Map<String, Any?>) -> JsonElement,
) {
    private var deferredActor: MyWorkReadActor? = null
    private var deferredFailure: MyWorkReadFailure? = null
    @Synchronized private fun admission(actor: MyWorkReadActor) {
        if (!actor.matches(deferredActor)) { deferredActor = null; deferredFailure = null }
        deferredFailure?.takeIf { (it.retryAtMs ?: 0) > clock() }?.let { throw it }
    }
    @Synchronized private fun defer(actor: MyWorkReadActor, failure: MyWorkReadFailure) {
        if ((failure.retryAtMs ?: 0) > clock()) { deferredActor = actor; deferredFailure = failure }
    }
    private suspend fun read(actor: MyWorkReadActor, name: String, data: Map<String, Any?>): JsonElement {
        fun assertCurrent() {
            if (!actor.matches(currentActor())) throw CancellationException("My Work session changed")
        }
        assertCurrent()
        admission(actor)
        val response = try { request(actor.authorization(), name, data) }
        catch (failure: MyWorkReadFailure) {
            assertCurrent()
            defer(actor, failure)
            throw failure
        }
        assertCurrent()
        return response
    }

    suspend fun mission(actor: MyWorkReadActor, query: MyWorkReadQuery, page: Int, nowMs: Long): MyWorkReadPage {
        val response = MyWorkReadContract.page(read(actor, "getMyMission", query.mission(page, nowMs)))
        require(response.page == page) { "My Work page changed; refresh to continue" }
        return response
    }

    suspend fun search(actor: MyWorkReadActor, query: String, nowMs: Long): List<MyWorkReadItem> {
        val text = query.trim()
        require(text.codePointCount(0, text.length) >= 2 && nowMs >= 0)
        return MyWorkReadContract.search(read(actor, "searchMyMission",
            mapOf("query" to query.trim(), "now" to nowMs, "limit" to 30)))
    }

    suspend fun summary(actor: MyWorkReadActor, query: MyWorkReadQuery): MyWorkReadSummary =
        MyWorkReadContract.summary(read(actor, "getWorkSummary", query.summary()))
}
