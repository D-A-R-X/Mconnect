package com.manjugroups.m_connect.calls

import java.net.URI
import com.manjugroups.m_connect.network.MobileDialerConfigResponse

/** New outbound only: never consulted by hangup, incoming pickup or live audio. */
object OutboundDialerAccess {
    const val DENIED = "Your Mconnect agent mapping is unavailable or disabled. Contact an administrator."
    private var actor: String? = null
    private var latest: MobileDialerConfigResponse? = null
    private var revision = 0L

    @Synchronized fun begin(): Long { latest = null; return ++revision }

    @Synchronized fun observed(ticket: Long, token: String?, config: MobileDialerConfigResponse?) {
        if (ticket != revision) return
        actor = token
        latest = config
    }

    @Synchronized fun clear() { ++revision; actor = null; latest = null }

    @Synchronized fun permits(config: MobileDialerConfigResponse?, token: String?, now: Long = System.currentTimeMillis()): Boolean =
        !token.isNullOrBlank() && token == actor && config == latest && eligible(config, now)

    @Synchronized fun admit(config: MobileDialerConfigResponse?, token: String?, now: Long = System.currentTimeMillis(), prepare: () -> Unit): Boolean {
        if (!permits(config, token, now)) return false
        prepare()
        return true
    }

    @Synchronized fun dispatch(command: String, config: MobileDialerConfigResponse?, token: String?, now: Long = System.currentTimeMillis(), send: () -> Unit): Boolean {
        if (command == "call" && !permits(config, token, now)) return false
        send()
        return true
    }

    fun eligible(config: MobileDialerConfigResponse?, now: Long = System.currentTimeMillis()): Boolean {
        val mapping = config?.mapping ?: return false
        if (!config.success || !config.configured || mapping.active == false || config.features?.outbound == false ||
            mapping.token.isNullOrBlank() || mapping.extension.isNullOrBlank()) return false
        return true
    }
}

/** Only these origins may control the embedded audio phone. */
object CallSecurity {
    fun acceptBridgeMessage(expected: String?, provided: String?) = !expected.isNullOrBlank() && expected == provided
    private fun origin(raw: String): String? = runCatching {
        val u = URI(raw)
        if (u.scheme != "https" || u.rawUserInfo != null || u.port !in listOf(-1, 443)) null
        else u.host?.lowercase()?.let { "https://$it" }
    }.getOrNull()
    fun trustedDialerOrigin(raw: String) = origin(raw) == "https://dialer.theairix.com"
    fun trustedPage(raw: String) = raw == "about:blank" || origin(raw) in setOf(
        "https://dialer.theairix.com", "https://mg.theairix.com",
    )
}

/** One preparation across screens; an old owner cannot release a newer request. */
class CallPreparationGate {
    private var next = 0L
    private var owner: Long? = null
    @Synchronized fun acquire(): Long? {
        if (owner != null) return null
        return (++next).also { owner = it }
    }
    @Synchronized fun release(lease: Long) { if (owner == lease) owner = null }
    companion object { val shared = CallPreparationGate() }
}
