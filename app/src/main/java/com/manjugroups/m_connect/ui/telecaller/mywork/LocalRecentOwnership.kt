package com.manjugroups.m_connect.ui.telecaller.mywork

import com.google.gson.Gson
import androidx.annotation.Keep
import com.manjugroups.m_connect.telecaller.mywork.OptionalWorkHttpPolicy

/*
 * MMS: the My Work keypad's Recents is its OWN store (this file), filled from
 * the calls My Work sees through [com.manjugroups.m_connect.calls.CallManager].
 * The MMS dialer's DialerRecentCallStore is never read or written here.
 */

/** One row of the My Work Recents list (same shape as the dialer's recent call). */
@Keep
data class MyWorkRecentCall(
    val number: String,
    val direction: String,
    val status: String,
    val startedAt: Long,
    val durationSeconds: Long,
)

/** Local history identity only; never grants call/read authority or stores a bearer token. */
@Keep
data class DialerRecentOwner private constructor(val staffId: String, val origin: String) {
    val key get() = "mms.mywork.recents.v1.${hex(origin)}.${hex(staffId)}"
    companion object {
        fun create(staffId: String?, authoritativeApi: String): DialerRecentOwner? {
            if (staffId == null || !staffId.matches(Regex("[A-Za-z0-9:_-]{1,256}"))) return null
            val origin = OptionalWorkHttpPolicy.origin(authoritativeApi) ?: return null
            return DialerRecentOwner(staffId, origin)
        }
        private fun hex(value: String) = value.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}

/** Immutable per-call attribution. Account changes clear publication, not active calls. */
class LocalRecentOwnership {
    var current: DialerRecentOwner? = null; private set
    private var pending: Pair<String, DialerRecentOwner?>? = null
    data class Destination(val owner: DialerRecentOwner, val publish: Boolean)
    fun bind(owner: DialerRecentOwner?): Boolean {
        val changed = current != owner; current = owner; return changed
    }
    fun begin(callId: String, provenOwner: DialerRecentOwner?): Boolean {
        if (callId.isBlank() || pending != null) return false
        pending = callId to provenOwner; return true
    }
    fun finish(callId: String): Destination? {
        val captured = pending?.takeIf { it.first == callId } ?: return null
        pending = null
        val owner = captured.second ?: return null
        return Destination(owner, owner == current)
    }
}

interface RecentKeyValueStore {
    fun read(key: String): String?
    fun write(key: String, value: String)
}

/** Only the new scoped namespace is supplied by the production adapter. */
class ScopedDialerRecentStore(private val storage: RecentKeyValueStore) {
    @Keep
    private data class Envelope(val schema: Int, val owner: DialerRecentOwner, val calls: List<MyWorkRecentCall>)
    private val gson = Gson()
    fun read(owner: DialerRecentOwner?): List<MyWorkRecentCall>? {
        if (owner == null) return null
        val raw = storage.read(owner.key) ?: return emptyList()
        if (raw.length > 128_000) return null
        return runCatching {
            val decoded = gson.fromJson(raw, Envelope::class.java)
            val rows: List<MyWorkRecentCall?>? = decoded.calls
            if (decoded.schema != 1 || decoded.owner != owner || rows == null || rows.size > 20 || rows.any { it == null }) null
            else rows.filterNotNull()
        }.getOrNull()
    }
    fun append(owner: DialerRecentOwner?, call: MyWorkRecentCall): Boolean {
        if (owner == null) return false
        val previous = read(owner) ?: return false // preserve malformed/unknown bytes
        storage.write(owner.key, gson.toJson(Envelope(1, owner, (listOf(call) + previous).take(20))))
        return true
    }
}

/** Production metadata hooks. No method changes registration, call admission or audio. */
class LocalRecentBridgeHooks(private val store: ScopedDialerRecentStore) {
    private val ownership = LocalRecentOwnership()
    private var registeredNonce: String? = null
    private var registeredOwner: DialerRecentOwner? = null
    @Volatile var activeCaptureId: String? = null; private set

    @Synchronized fun bind(owner: DialerRecentOwner?) = ownership.bind(owner)

    /** A reused WebView nonce can lose attribution, but can never gain another owner. */
    @Synchronized fun registerBridge(nonce: String?, owner: DialerRecentOwner?) {
        if (nonce.isNullOrBlank()) return
        if (registeredNonce != nonce) {
            registeredNonce = nonce
            registeredOwner = owner
        } else if (registeredOwner != owner) registeredOwner = null
    }

    @Synchronized fun forgetBridge() { registeredNonce = null; registeredOwner = null }

    @Synchronized fun beginOutgoing(callId: String, initiatingOwner: DialerRecentOwner?): Boolean =
        begin(callId, initiatingOwner?.takeIf { it == ownership.current })

    @Synchronized fun beginIncoming(callId: String, nonce: String?, registered: Boolean): Boolean {
        val proven = registeredOwner?.takeIf {
            registered && nonce != null && nonce == registeredNonce && it == ownership.current
        }
        return begin(callId, proven)
    }

    private fun begin(callId: String, owner: DialerRecentOwner?): Boolean {
        if (!ownership.begin(callId, owner)) return false
        activeCaptureId = callId
        return true
    }

    /** Consume even missing-number/unknown-owner finishes; never consume a newer capture. */
    @Synchronized fun finish(callId: String?, call: MyWorkRecentCall?): Boolean {
        if (callId == null) return false
        val destination = ownership.finish(callId)
        if (activeCaptureId == callId) activeCaptureId = null
        if (destination == null || call == null) return false
        return runCatching { store.append(destination.owner, call) }.getOrDefault(false)
    }

    /** Explicit UI open only. Never reads legacy/global preferences. */
    @Synchronized fun readCurrent(): List<MyWorkRecentCall>? = runCatching { store.read(ownership.current) }.getOrNull()
}

/**
 * Production wiring for the My Work Recents: a SharedPreferences file of its
 * own, fed by [com.manjugroups.m_connect.calls.CallManager] (dialer events My
 * Work already observes). Each call is attributed to the staff signed in when
 * it started; a different staff never sees it.
 */
object MyWorkRecents {
    private const val PREFS = "mms_my_work_recents"
    @Volatile private var hooks: LocalRecentBridgeHooks? = null
    @Volatile private var appContext: android.content.Context? = null

    fun install(context: android.content.Context) {
        if (hooks != null) return
        synchronized(this) {
            if (hooks != null) return
            val app = context.applicationContext
            val prefs = app.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
            appContext = app
            hooks = LocalRecentBridgeHooks(ScopedDialerRecentStore(object : RecentKeyValueStore {
                override fun read(key: String): String? = prefs.getString(key, null)
                override fun write(key: String, value: String) { prefs.edit().putString(key, value).apply() }
            }))
            com.manjugroups.m_connect.calls.CallManager.transitionObserver = ::onTransition
        }
    }

    private fun currentOwner(): DialerRecentOwner? {
        val context = appContext ?: return null
        val session = com.manjugroups.m_connect.auth.SessionManager(context)
        if (session.token.isNullOrBlank()) return null
        return DialerRecentOwner.create(session.staffId, com.manjugroups.m_connect.BuildConfig.BASE_URL)
    }

    private fun onTransition(previous: com.manjugroups.m_connect.calls.CallSnapshot, next: com.manjugroups.m_connect.calls.CallSnapshot) {
        val h = hooks ?: return
        runCatching {
            if (next.isLive && next.seq != previous.seq) {
                val owner = currentOwner()
                h.bind(owner)
                h.beginOutgoing("call-${next.seq}", owner)
            } else if (previous.isLive && !next.isLive && next.seq == previous.seq) {
                h.bind(currentOwner())
                h.finish("call-${next.seq}", row(next))
            }
        }
    }

    internal fun row(call: com.manjugroups.m_connect.calls.CallSnapshot): MyWorkRecentCall? {
        val number = call.number?.let(DialerNumberInput::parse) ?: return null
        val incoming = call.direction == com.manjugroups.m_connect.calls.CallDirection.INCOMING
        val status = when {
            call.answeredAt != null -> "Answered"
            incoming -> "Missed"
            else -> "Not connected"
        }
        val talk = if (call.answeredAt != null && call.endedAt != null) ((call.endedAt - call.answeredAt) / 1000L).coerceAtLeast(0) else 0L
        return MyWorkRecentCall(number, if (incoming) "incoming" else "outgoing", status, call.startedAt, talk)
    }

    /** Explicit Recents open only; null = unavailable (signed out / unreadable). */
    fun readCurrent(): List<MyWorkRecentCall>? {
        val h = hooks ?: return null
        h.bind(currentOwner())
        return h.readCurrent()
    }
}
