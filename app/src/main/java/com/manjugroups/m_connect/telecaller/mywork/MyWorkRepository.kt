package com.manjugroups.m_connect.telecaller.mywork

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.telecaller.core.TelecallerCore
import com.manjugroups.m_connect.ui.common.LocalCache

/** What the My Work screens need from core; a fake in tests. */
interface MyWorkSource {
    /** Fakes may remain session-neutral; the real source must have a proven staff identity. */
    fun requiresSessionBinding(): Boolean = false
    fun sessionIdentity(): WorkSessionIdentity? = null
    /** The production source pins the initiating actor before the core client can sample a session. */
    fun forSession(identity: WorkSessionIdentity?): MyWorkSource = this
    suspend fun mission(filters: WorkFilters, page: Int, nowMs: Long): MissionPage
    /** Lightweight counter refresh (`mywork/getMyMission` with `countsOnly: true`). */
    suspend fun missionCounts(filters: WorkFilters, nowMs: Long): MissionPage = mission(filters, 1, nowMs)
    /** Resolve authoritative dialer call target via `leads/getDialerCallTarget`. */
    suspend fun dialerCallTarget(leadId: String): com.manjugroups.m_connect.calls.DialerCallTarget? = null
    suspend fun search(query: String, nowMs: Long): List<MissionItem>
    /**
     * AX-276: My Work search narrowed by the telecaller / organization-type
     * filters. With default filters it is the plain [search] request.
     */
    suspend fun search(query: String, nowMs: Long, filters: WorkFilters): List<MissionItem> = search(query, nowMs)
    /** Explicit keypad lookup only; the real adapter rejects malformed replies. */
    suspend fun searchForKeypad(query: String, nowMs: Long, filters: WorkFilters): List<MissionItem> = search(query, nowMs, filters)
    /** AX-276: `mywork/getMyMissionStaffDirectory` (server-scoped); null when unavailable. */
    suspend fun staffDirectory(): WorkStaffDirectory? = null
    suspend fun organizationTypes(): List<WorkOrgOption> = emptyList()
    fun optionalReadIdentity(): WorkReadIdentity? = null
    suspend fun timeline(leadId: String): LeadTimelineData?
    suspend fun verification(leadId: String): LeadVerification? = throw UnsupportedOperationException("Call verification unavailable")
    // MMS: no field-visit history or profile safe-save reads (Airix AX-314/315/316 endpoints, not in MMS core).
    /** AX-243: today's numbers (dashboard/overview, own scope); null when unavailable. */
    suspend fun dayStats(nowMs: Long): com.manjugroups.m_connect.telecaller.dashboard.DayStats? = null
}

/** Strict shape for the optional keypad projection; ordinary work parsing is unchanged. */
internal object KeypadSearchPayload {
    fun decode(element: JsonElement?): List<MissionItem> {
        check(element?.isJsonArray == true) { "Lead lookup unavailable" }
        val array = element!!.asJsonArray
        for (row in array) {
            check(row.isJsonObject) { "Lead lookup unavailable" }
            val obj = row.asJsonObject
            val id = obj.get("id")
            check(id?.isJsonPrimitive == true && id.asJsonPrimitive.isString && id.asString.isNotBlank()) { "Lead lookup unavailable" }
            for (key in listOf("coreLeadId", "clientName", "phone")) {
                val value = obj.get(key)
                check(value == null || value.isJsonNull || (value.isJsonPrimitive && value.asJsonPrimitive.isString)) { "Lead lookup unavailable" }
            }
        }
        return MissionParser.items(element).also { check(it.size == array.size()) { "Lead lookup unavailable" } }
    }
}

/** Last good page 1 per view, for an instant first paint (cache-first loading). */
interface MyWorkCache {
    fun load(viewKey: String): MissionPage?
    fun save(viewKey: String, page: MissionPage)

    /** Capture the initiating request; fake/NONE caches retain their existing in-memory API. */
    fun snapshot(identity: WorkSessionIdentity?, isCurrent: () -> Boolean): MyWorkCache {
        val delegate = this
        return object : MyWorkCache {
            override fun load(viewKey: String) = if (isCurrent()) delegate.load(viewKey) else null
            override fun save(viewKey: String, page: MissionPage) { if (isCurrent()) delegate.save(viewKey, page) }
        }
    }

    companion object {
        val NONE = object : MyWorkCache {
            override fun load(viewKey: String): MissionPage? = null
            override fun save(viewKey: String, page: MissionPage) = Unit
        }
    }
}

class CoreMyWorkSource(private val context: Context, private val expectedSession: WorkSessionIdentity? = null) : MyWorkSource {
    private val client get() = TelecallerCore.client(context)
    override fun requiresSessionBinding() = true
    override fun sessionIdentity(): WorkSessionIdentity? {
        val session = SessionManager(context)
        return WorkSessionIdentity.create(session.token, session.staffId, com.manjugroups.m_connect.BuildConfig.BASE_URL)
    }
    override fun forSession(identity: WorkSessionIdentity?): MyWorkSource {
        if (identity == null) throw kotlinx.coroutines.CancellationException("Session unavailable")
        return CoreMyWorkSource(context, identity)
    }
    private fun assertSession() {
        if (expectedSession != null && sessionIdentity() != expectedSession) throw kotlinx.coroutines.CancellationException("Session changed")
    }
    private suspend fun call(module: String, method: String, args: Map<String, Any?>): JsonElement {
        assertSession()
        val result = client.call(module, method, args, expectedSessionBearer = expectedSession?.expectedSessionBearer)
        assertSession()
        return result
    }

    override fun optionalReadIdentity(): WorkReadIdentity? {
        val actor = SessionManager(context).token?.takeIf { it.isNotBlank() } ?: return null
        val origin = OptionalWorkHttpPolicy.origin(com.manjugroups.m_connect.BuildConfig.BASE_URL) ?: return null
        return WorkReadIdentity(actor, origin)
    }

    // MMS: no organizationTypes() override. The web My Work page has no org-type
    // filter (MMS_SHOW_ORG_TYPE_FILTER), and the Airix filter-options route isn't on MMS.

    override suspend fun mission(filters: WorkFilters, page: Int, nowMs: Long): MissionPage =
        MissionParser.page(call("mywork", "getMyMission", MyWorkFormat.missionRequest(filters, page, nowMs)))
            ?: MissionPage()

    override suspend fun missionCounts(filters: WorkFilters, nowMs: Long): MissionPage =
        MissionParser.page(call("mywork", "getMyMission", MyWorkFormat.missionRequest(filters, 1, nowMs, countsOnly = true)))
            ?: MissionPage()

    override suspend fun dialerCallTarget(leadId: String): com.manjugroups.m_connect.calls.DialerCallTarget? {
        if (leadId.isBlank()) return null
        return com.manjugroups.m_connect.calls.DialerCallTargetParser.parse(
            call("leads", "getDialerCallTarget", com.manjugroups.m_connect.calls.DialerCallTargetParser.request(leadId)),
        )
    }

    override suspend fun search(query: String, nowMs: Long): List<MissionItem> {
        val data = MyWorkFormat.searchRequest(query, nowMs) ?: return emptyList()
        return MissionParser.items(call("mywork", "searchMyMission", data))
    }

    override suspend fun search(query: String, nowMs: Long, filters: WorkFilters): List<MissionItem> {
        val data = MyWorkFormat.searchRequest(query, nowMs, filters) ?: return emptyList()
        return MissionParser.items(call("mywork", "searchMyMission", data))
    }

    override suspend fun searchForKeypad(query: String, nowMs: Long, filters: WorkFilters): List<MissionItem> {
        val data = MyWorkFormat.searchRequest(query, nowMs, filters)
            ?: throw IllegalArgumentException("Enter a full phone number")
        return KeypadSearchPayload.decode(call("mywork", "searchMyMission", data))
    }

    /** Same session-exchange JWT and scope checks as the web; empty body. */
    override suspend fun staffDirectory(): WorkStaffDirectory? =
        MissionParser.staffDirectory(call("mywork", "getMyMissionStaffDirectory", emptyMap<String, Any?>()))

    override suspend fun dayStats(nowMs: Long) =
        com.manjugroups.m_connect.telecaller.dashboard.DayStatsParser.parse(
            call("dashboard", "overview", com.manjugroups.m_connect.telecaller.dashboard.DayStatsParser.request(MyWorkFormat.dayKey(nowMs))),
        )

    override suspend fun timeline(leadId: String): LeadTimelineData? =
        LeadTimelineParser.parse(
            call("leads", "getPhoneTimeline", mapOf("leadId" to leadId, "includeCallDetails" to true)),
        )

    override suspend fun verification(leadId: String): LeadVerification? {
        if (expectedSession == null) throw kotlinx.coroutines.CancellationException("Session unavailable")
        require(leadId.isNotBlank()) { "Call verification unavailable" }
        return LeadVerification.parse(call("leads", "getCallVerificationById", mapOf("leadId" to leadId)), leadId)
    }
}

/**
 * Stores the raw core page as JSON text and re-parses it with [MissionParser],
 * so a cached copy goes through the same lenient reader as a live one.
 */
internal interface MyWorkCacheStorage {
    fun read(key: String): String?
    fun write(key: String, value: String)
}

class LocalMyWorkCache internal constructor(
    private val storage: MyWorkCacheStorage,
    private val currentIdentity: () -> WorkSessionIdentity?,
) : MyWorkCache {
    constructor(context: Context) : this(object : MyWorkCacheStorage {
        override fun read(key: String) = LocalCache.get(context, key, String::class.java)
        override fun write(key: String, value: String) { LocalCache.put(context, key, value, System.currentTimeMillis()) }
    }, {
        val session = SessionManager(context)
        WorkSessionIdentity.create(session.token, session.staffId, com.manjugroups.m_connect.BuildConfig.BASE_URL)
    })
    private val gson = Gson()
    // Legacy unscoped entry points cannot read any staff/me fallback keys.
    override fun load(viewKey: String): MissionPage? = null
    override fun save(viewKey: String, page: MissionPage) = Unit

    override fun snapshot(identity: WorkSessionIdentity?, isCurrent: () -> Boolean): MyWorkCache {
        fun allowed() = identity != null && isCurrent() && currentIdentity() == identity
        fun key(viewKey: String) = "mywork_v2_${identity?.ownerKey}_$viewKey"
        return object : MyWorkCache {
            override fun load(viewKey: String): MissionPage? {
                if (!allowed()) return null
                return runCatching {
                    val raw = storage.read(key(viewKey)) ?: return@runCatching null
                    if (!allowed()) return@runCatching null
                    MissionParser.page(JsonParser.parseString(raw))
                }.getOrNull()
            }
            override fun save(viewKey: String, page: MissionPage) {
                if (!allowed()) return
                val raw = gson.toJson(toJson(page))
                if (allowed()) runCatching { storage.write(key(viewKey), raw) }
            }
        }
    }

    private fun toJson(page: MissionPage): JsonElement = gson.toJsonTree(page)
}
