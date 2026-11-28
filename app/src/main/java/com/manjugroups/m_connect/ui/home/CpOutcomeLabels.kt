package com.manjugroups.m_connect.ui.home

/**
 * The CP outcome as staff saw it in the picker, for the "Outcome Completed"
 * sheet (MMS-279). [svFixed]: an SV-fixed CP, whose Site Visit and Not
 * Interested options read "Confirmed / Rescheduled" and "/ Cancelled".
 * Null when there is no outcome to show.
 */
internal fun cpOutcomeCompletedLabel(outcome: String?, svFixed: Boolean): String? {
    val key = outcome?.trim()?.lowercase()?.replace('-', '_')
    if (key.isNullOrEmpty()) return null
    return when (key) {
        "converted_to_booking", "booking" -> "Converted as Booking"
        "converted_to_site_visit", "site_visit" ->
            if (svFixed) "Site Visit Confirmed / Rescheduled" else "Site Visit"
        "postponed", "follow_up" -> "Follow-up"
        "not_interested" -> if (svFixed) "Client Not Interested / Cancelled" else "Client Not Interested"
        "rejected" -> "Rejected"
        "cancelled" -> "Cancelled"
        "interested" -> "Interested"
        "other" -> "Others"
        "old_client_visited" -> "Old client visited"
        "gift_distributed" -> "Gift distributed"
        "collection_done" -> "Collection done"
        "not_collected" -> "Not collected"
        else -> key.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }
}

/**
 * The SV-fixed CP outcome picker (MMS-279), in the order staff see it:
 * key (as the picker returns it) to label.
 */
internal fun svFixedCpOutcomeOptions(): List<Pair<String, String>> = listOf(
    "SITE_VISIT" to "Site Visit Confirmed / Rescheduled",
    "BOOKING" to "Converted as Booking",
    "NOT_INTERESTED" to "Client Not Interested / Cancelled",
    "REJECT" to "Rejected",
)

internal fun svFixedCpOutcomeIcon(key: String): Int = when (key) {
    "SITE_VISIT" -> com.manjugroups.m_connect.R.drawable.ic_outcome_site_visit
    "BOOKING" -> com.manjugroups.m_connect.R.drawable.ic_outcome_booking
    else -> com.manjugroups.m_connect.R.drawable.ic_outcome_not_interested
}
