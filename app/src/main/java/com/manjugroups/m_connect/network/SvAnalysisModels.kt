package com.manjugroups.m_connect.network

/**
 * Site Visit Analysis (read-only): the phone copy of the web page
 * /marketing/site-visits/analysis. Served by
 * `GET api/marketing/siteVisits/analysis/summary` and `.../list`.
 *
 * Every field is nullable with a default: one unexpected value must never
 * fail the whole parse (see the Gson traps noted in AGENT_LOG).
 */

/** One count per status box. Keys match the server's bucket names. */
data class SvAnalysisCounts(
    val pending: Int? = null,
    val scheduled: Int? = null,
    val enroute: Int? = null,
    val onsite: Int? = null,
    val counselling: Int? = null,
    val completed: Int? = null,
    val cancelled: Int? = null,
)

/** One AVP's row. `avpStaffId` is null for SVs without an AVP (avpKey "none"). */
data class SvAnalysisAvp(
    val avpKey: String? = null,
    val avpStaffId: String? = null,
    val name: String? = null,
    val total: Int? = null,
    val counts: SvAnalysisCounts? = null,
)

data class SvAnalysisSummaryResponse(
    val success: Boolean? = null,
    val date: String? = null,
    val total: Int? = null,
    val counts: SvAnalysisCounts? = null,
    /** Already sorted by the server, busiest first. */
    val avps: List<SvAnalysisAvp>? = null,
    /** The day had more SVs than the server counts at once. */
    val truncated: Boolean? = null,
    val error: String? = null,
)

/** One SV behind a count. `kind` is "visit" or "handoff" (awaiting the GM). */
data class SvAnalysisRow(
    val id: String? = null,
    val kind: String? = null,
    val bucket: String? = null,
    val clientName: String? = null,
    val mobileNumber: String? = null,
    val projectName: String? = null,
    /** YYYY-MM-DD */
    val scheduledDate: String? = null,
    /** "09:30", "15:00" or "02:00 pm" */
    val scheduledTime: String? = null,
    val telecallerName: String? = null,
    val avpName: String? = null,
    val gmName: String? = null,
)

data class SvAnalysisListResponse(
    val success: Boolean? = null,
    val rows: List<SvAnalysisRow>? = null,
    val total: Int? = null,
    val hasMore: Boolean? = null,
    val error: String? = null,
)
