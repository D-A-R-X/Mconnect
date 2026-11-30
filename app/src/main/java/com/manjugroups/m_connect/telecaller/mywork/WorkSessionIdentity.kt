package com.manjugroups.m_connect.telecaller.mywork

enum class WorkSessionChange { UNCHANGED, RENEWED, OWNER_CHANGED }

/** Session receipts stay in memory; only the staff/origin owner enters a cache key. */
class WorkSessionIdentity private constructor(
    private val actor: String,
    val staffId: String,
    val origin: String,
) {
    internal val rawActor: String get() = actor
    internal val expectedSessionBearer: String get() = "Bearer $actor"
    fun sameOwner(other: WorkSessionIdentity?) = other != null && staffId == other.staffId && origin == other.origin
    internal val ownerKey: String get() = "${hex(origin)}_${hex(staffId)}"
    override fun equals(other: Any?) = other is WorkSessionIdentity && sameOwner(other) && actor == other.actor
    override fun hashCode() = 31 * (31 * actor.hashCode() + staffId.hashCode()) + origin.hashCode()
    override fun toString() = "WorkSessionIdentity(redacted)"
    companion object {
        fun create(actor: String?, staffId: String?, authoritativeApi: String): WorkSessionIdentity? {
            if (actor.isNullOrBlank() || staffId == null || !staffId.matches(Regex("[A-Za-z0-9:_-]{1,256}"))) return null
            return OptionalWorkHttpPolicy.origin(authoritativeApi)?.let { WorkSessionIdentity(actor, staffId, it) }
        }
        private fun hex(value: String): String = value.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
