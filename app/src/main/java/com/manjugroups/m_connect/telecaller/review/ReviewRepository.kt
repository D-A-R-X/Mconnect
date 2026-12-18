package com.manjugroups.m_connect.telecaller.review

import android.content.Context
import com.google.gson.JsonElement
import com.manjugroups.m_connect.BuildConfig
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.network.AppBuildHeaders
import com.manjugroups.m_connect.telecaller.core.TelecallerCore
import com.manjugroups.m_connect.telecaller.mywork.MissionParser
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit

data class CallsPage(val rows: List<CallDetail>, val nextCursor: String?, val done: Boolean)

data class CallsQuery(val status: String? = null, val dateFrom: String, val dateTo: String, val callScope: String = "own")

interface ReviewSource {
    suspend fun call(callId: String): CallDetail?
    suspend fun transcript(callId: String): TranscriptData?
    suspend fun setAgentSpeaker(transcriptId: String, agentSpeakerId: String)
    suspend fun rerun(leadId: String, callId: String): String?
    suspend fun calls(query: CallsQuery, cursor: String?): CallsPage
    suspend fun playableRecording(raw: String?): String?
}

class CoreReviewSource(private val context: Context) : ReviewSource {
    private val client get() = TelecallerCore.client(context)

    override suspend fun call(callId: String): CallDetail? =
        CallDetailParser.parse(client.call("calls", "getById", mapOf("id" to callId, "callScope" to "all")))

    override suspend fun transcript(callId: String): TranscriptData? =
        CallDetailParser.transcript(client.call("calls", "transcriptByCallId", mapOf("callId" to callId)))

    override suspend fun setAgentSpeaker(transcriptId: String, agentSpeakerId: String) {
        client.call("ai", "setTranscriptAgentSpeaker", mapOf("transcriptId" to transcriptId, "agentSpeakerId" to agentSpeakerId))
    }

    override suspend fun rerun(leadId: String, callId: String): String? {
        val data = client.call("ai", "rerun", mapOf("leadId" to leadId, "callId" to callId))
        return data.takeIf { it.isJsonObject }?.asJsonObject?.let { MissionParser.str(it, "stage") }
    }

    override suspend fun calls(query: CallsQuery, cursor: String?): CallsPage {
        val data = client.call(
            "calls", "listPaginated",
            mapOf(
                "paginationOpts" to mapOf("numItems" to PAGE, "cursor" to cursor),
                "status" to query.status,
                "dateFrom" to query.dateFrom,
                "dateTo" to query.dateTo,
                "callScope" to query.callScope,
            ),
        )
        return ReviewParsers.callsPage(data)
    }

    override suspend fun playableRecording(raw: String?): String? {
        val url = RecordingUrl.resolve(raw, BuildConfig.STORAGE_BASE_URL) ?: return null
        if (!RecordingUrl.needsSession(url, BuildConfig.STORAGE_BASE_URL)) return url
        val token = SessionManager(context).token?.takeIf { it.isNotBlank() } ?: throw IOException("Please sign in again")
        return resolveRecordingPlayback(noRedirects, url, token, context.cacheDir, { SessionManager(context).token == token })
    }

    companion object {
        const val PAGE = 30
        private val noRedirects: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .addInterceptor(AppBuildHeaders.interceptor)
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS)
                .build()
        }
    }
}

object ReviewParsers {
    fun callsPage(element: JsonElement?): CallsPage {
        val o = element?.takeIf { it.isJsonObject }?.asJsonObject ?: return CallsPage(emptyList(), null, true)
        val rows = o.get("page")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { CallDetailParser.parse(it) }.orEmpty()
        val done = MissionParser.bool(o, "isDone") ?: true
        return CallsPage(rows, MissionParser.str(o, "continueCursor")?.takeIf { !done }, done)
    }
}
