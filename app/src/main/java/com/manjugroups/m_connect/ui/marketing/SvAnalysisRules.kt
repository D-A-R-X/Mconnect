package com.manjugroups.m_connect.ui.marketing

import com.manjugroups.m_connect.network.MarketingProject
import com.manjugroups.m_connect.network.SvAnalysisAvp
import com.manjugroups.m_connect.network.SvAnalysisCounts
import com.manjugroups.m_connect.network.SvAnalysisRow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * SV Analysis (read-only): the phone copy of the web Site Visit Analysis page.
 * Pure logic only, so it is covered by JVM tests: the status boxes, labels,
 * date/time formatting, what a tapped count asks the list endpoint for, the
 * sheet title, and the small in-memory cache that makes a re-open instant.
 */

/** The seven status boxes, in the web page's order. [key] is the server's bucket name. */
internal enum class SvAnalysisBucket(val key: String, val label: String, val shortLabel: String) {
    PENDING("pending", "Fixed (pending confirmation)", "Fixed"),
    SCHEDULED("scheduled", "Scheduled", "Scheduled"),
    ENROUTE("enroute", "En route", "En route"),
    ONSITE("onsite", "On site", "On site"),
    COUNSELLING("counselling", "On counselling", "Counselling"),
    COMPLETED("completed", "Completed", "Completed"),
    CANCELLED("cancelled", "Cancelled", "Cancelled");

    companion object {
        fun fromKey(key: String?): SvAnalysisBucket? {
            val wanted = key?.trim()?.lowercase(Locale.US) ?: return null
            return entries.firstOrNull { it.key == wanted }
        }
    }
}

/**
 * What one tapped count lists.
 * [bucket] null = every status; [avpKey] null = every AVP.
 * [count] is the number shown on what was tapped (the sheet title until the
 * list answers with its own total).
 */
internal data class SvAnalysisSelection(
    val bucket: SvAnalysisBucket?,
    val avpKey: String?,
    val avpName: String?,
    val count: Int,
) {
    companion object {
        /** A status card. */
        fun status(bucket: SvAnalysisBucket, count: Int) = SvAnalysisSelection(bucket, null, null, count)

        /** The Total SVs card. */
        fun total(count: Int) = SvAnalysisSelection(null, null, null, count)

        /** One AVP's status chip. */
        fun avpStatus(avpKey: String, avpName: String, bucket: SvAnalysisBucket, count: Int) =
            SvAnalysisSelection(bucket, avpKey, avpName, count)

        /** One AVP's "Total N". */
        fun avpTotal(avpKey: String, avpName: String, count: Int) =
            SvAnalysisSelection(null, avpKey, avpName, count)
    }
}

/** The list endpoint's query for one selection. Null fields are left out of the URL. */
internal data class SvAnalysisListQuery(
    val date: String,
    val projectId: String?,
    val bucket: String?,
    val avpKey: String?,
    val limit: Int,
)

internal object SvAnalysisRules {

    /** Rows per list request, and the step "Load more" adds. */
    const val PAGE_SIZE = 50

    /** The server's list cap. */
    const val MAX_LIMIT = 200

    /** The AVP key the server uses for SVs without an AVP. */
    const val NO_AVP_KEY = "none"

    private val IST: TimeZone = TimeZone.getTimeZone("Asia/Kolkata")
    private val YMD = Regex("""^(\d{4})-(\d{2})-(\d{2})$""")
    private val TIME = Regex("""^(\d{1,2}):(\d{2})(?::\d{2})?\s*([AaPp])?\.?\s*[Mm]?\.?$""")

    // ── Counts ──

    fun count(counts: SvAnalysisCounts?, bucket: SvAnalysisBucket): Int {
        val value = when (bucket) {
            SvAnalysisBucket.PENDING -> counts?.pending
            SvAnalysisBucket.SCHEDULED -> counts?.scheduled
            SvAnalysisBucket.ENROUTE -> counts?.enroute
            SvAnalysisBucket.ONSITE -> counts?.onsite
            SvAnalysisBucket.COUNSELLING -> counts?.counselling
            SvAnalysisBucket.COMPLETED -> counts?.completed
            SvAnalysisBucket.CANCELLED -> counts?.cancelled
        }
        return (value ?: 0).coerceAtLeast(0)
    }

    /** An AVP card's chips: only the non-zero statuses, in box order. */
    fun chips(counts: SvAnalysisCounts?): List<Pair<SvAnalysisBucket, Int>> =
        SvAnalysisBucket.entries.map { it to count(counts, it) }.filter { it.second > 0 }

    /** "Scheduled 3". */
    fun chipText(bucket: SvAnalysisBucket, count: Int): String = "${bucket.shortLabel} $count"

    /** A zero count has nothing behind it, so tapping it asks the server nothing. */
    fun opensList(count: Int): Boolean = count > 0

    fun avpName(avp: SvAnalysisAvp): String =
        avp.name?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (avp.avpStaffId == null || avp.avpKey == NO_AVP_KEY) "No AVP" else "Unknown AVP"

    /** The key the list endpoint filters on; the server sends "none" for no AVP. */
    fun avpKey(avp: SvAnalysisAvp): String =
        avp.avpKey?.trim()?.takeIf { it.isNotEmpty() } ?: NO_AVP_KEY

    // ── Dates and times ──

    /** Today in India, as the server's YYYY-MM-DD. */
    fun istToday(nowMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = IST }.format(Date(nowMs))

    /** DatePicker result (month is 0-based) → YYYY-MM-DD. */
    fun pickerDate(year: Int, monthZeroBased: Int, day: Int): String =
        String.format(Locale.US, "%04d-%02d-%02d", year, monthZeroBased + 1, day)

    /** YYYY-MM-DD → (year, 0-based month, day) for the DatePicker; null when malformed. */
    fun pickerParts(ymd: String): Triple<Int, Int, Int>? {
        val match = YMD.matchEntire(ymd.trim()) ?: return null
        val (year, month, day) = match.destructured
        return Triple(year.toInt(), month.toInt() - 1, day.toInt())
    }

    /** "2026-12-07" → "07-12-2026"; anything else is shown as given. */
    fun displayDate(ymd: String): String {
        val match = YMD.matchEntire(ymd.trim()) ?: return ymd
        val (year, month, day) = match.destructured
        return "$day-$month-$year"
    }

    /**
     * "09:30" → "9:30 am", "15:00" → "3:00 pm", "02:00 pm" → "2:00 pm".
     * Blank → null; anything unreadable is shown as stored.
     */
    fun formatTime(raw: String?): String? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val match = TIME.matchEntire(text) ?: return text
        val hours = match.groupValues[1].toInt()
        val minutes = match.groupValues[2]
        if (minutes.toInt() > 59) return text
        val meridiem = match.groupValues[3].lowercase(Locale.US)
        return if (meridiem.isEmpty()) {
            if (hours > 23) return text
            "${if (hours % 12 == 0) 12 else hours % 12}:$minutes ${if (hours < 12) "am" else "pm"}"
        } else {
            if (hours !in 1..12) return text
            "$hours:$minutes ${meridiem}m"
        }
    }

    // ── The list sheet ──

    fun svCount(count: Int): String = if (count == 1) "1 SV" else "$count SVs"

    /**
     * "All SVs · 6", "Scheduled · 5 SVs", "VENKATESH BABU · Scheduled · 3 SVs",
     * "VENKATESH BABU · All · 4 SVs".
     */
    fun sheetTitle(selection: SvAnalysisSelection, total: Int): String {
        val name = selection.avpName?.trim()?.takeIf { it.isNotEmpty() }
        val status = selection.bucket?.shortLabel
        return when {
            name == null && status == null -> "All SVs · $total"
            name == null -> "$status · ${svCount(total)}"
            else -> "$name · ${status ?: "All"} · ${svCount(total)}"
        }
    }

    /** "07-12-2026 · All projects" under the sheet title. */
    fun sheetSubtitle(date: String, projectName: String?): String =
        "${displayDate(date)} · ${projectName?.trim()?.takeIf { it.isNotEmpty() } ?: "All projects"}"

    fun listQuery(
        date: String,
        projectId: String?,
        selection: SvAnalysisSelection,
        limit: Int = PAGE_SIZE,
    ): SvAnalysisListQuery = SvAnalysisListQuery(
        date = date,
        projectId = projectId?.trim()?.takeIf { it.isNotEmpty() },
        bucket = selection.bucket?.key,
        avpKey = selection.avpKey?.trim()?.takeIf { it.isNotEmpty() },
        limit = limit.coerceIn(1, MAX_LIMIT),
    )

    /** The limit for "Load more" (+50, at most 200), or null once at the cap. */
    fun nextLimit(current: Int): Int? =
        if (current >= MAX_LIMIT) null else (current + PAGE_SIZE).coerceAtMost(MAX_LIMIT)

    fun canLoadMore(hasMore: Boolean?, currentLimit: Int): Boolean =
        hasMore == true && currentLimit < MAX_LIMIT

    // ── One SV row ──

    fun customerName(row: SvAnalysisRow): String = row.clientName.clean() ?: "Unknown customer"

    /** The row's status pill; null when the server sent an unknown bucket. */
    fun rowBucket(row: SvAnalysisRow): SvAnalysisBucket? = SvAnalysisBucket.fromKey(row.bucket)

    /** "8390644344 · 9:30 am" (a handoff adds "Awaiting GM"); null parts are skipped. */
    fun contactLine(row: SvAnalysisRow): String? = listOfNotNull(
        row.mobileNumber.clean(),
        formatTime(row.scheduledTime),
        "Awaiting GM".takeIf { row.kind?.trim().equals("handoff", ignoreCase = true) },
    ).joinToString(" · ").takeIf { it.isNotEmpty() }

    fun projectLine(row: SvAnalysisRow): String? = row.projectName.clean()

    /** "TC: … · AVP: … · GM: …"; null parts are skipped. */
    fun peopleLine(row: SvAnalysisRow): String? = listOfNotNull(
        row.telecallerName.clean()?.let { "TC: $it" },
        row.avpName.clean()?.let { "AVP: $it" },
        row.gmName.clean()?.let { "GM: $it" },
    ).joinToString(" · ").takeIf { it.isNotEmpty() }

    private fun String?.clean(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

    // ── Errors ──

    enum class LoadError {
        /** 401: the app's session watchdog signs the user out. */
        SESSION,

        /** 403: no Site Visit Analysis access. */
        NO_ACCESS,

        /** 400, 5xx, no network: pull to refresh. */
        FAILED,
    }

    fun loadError(httpCode: Int?): LoadError = when (httpCode) {
        401 -> LoadError.SESSION
        403 -> LoadError.NO_ACCESS
        else -> LoadError.FAILED
    }

    // ── Filters and cache ──

    /** The project dropdown: by name, A–Z (case-insensitive); blank ids dropped. */
    fun sortProjects(projects: List<MarketingProject>): List<MarketingProject> =
        projects.filter { !it.id.isNullOrBlank() }
            .sortedBy { it.name?.trim()?.lowercase(Locale.US) ?: "￿" }

    fun projectLabel(project: MarketingProject): String = project.name.clean() ?: "Unnamed project"

    /** The project list rarely changes: a copy read this recently is reused on the next open. */
    const val PROJECTS_TTL_MS = 30 * 60_000L

    fun projectsFresh(savedAtMs: Long, nowMs: Long): Boolean =
        savedAtMs > 0L && nowMs - savedAtMs in 0 until PROJECTS_TTL_MS

    /** One cached summary per signed-in staff, day and project. */
    fun summaryKey(staffId: String?, date: String, projectId: String?): String =
        "${staffId.orEmpty()}|$date|${projectId.orEmpty()}"
}

/**
 * A small least-recently-used map kept for the app process. It lets the
 * screen paint the last counts for a (day, project) at once and refresh
 * quietly; keys carry the staff id so one user never sees another's counts.
 */
internal class SvAnalysisMemo<V : Any>(private val maxEntries: Int) {

    private val entries = object : LinkedHashMap<String, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun get(key: String): V? = entries[key]

    @Synchronized
    fun put(key: String, value: V) {
        entries[key] = value
    }

    @Synchronized
    fun size(): Int = entries.size
}
