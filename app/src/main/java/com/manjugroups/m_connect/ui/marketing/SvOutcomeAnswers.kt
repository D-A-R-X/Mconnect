package com.manjugroups.m_connect.ui.marketing

/**
 * SV outcome questions (SV & CP update flow, MMS-278), asked with Booking and
 * Booking Follow Up: Income Range, Budget Preferred, Repayment Mode, Villa /
 * Plot, Detailed Remarks and, for Booking, Reason for Booking.
 *
 * Keys and rules MUST match the web/server copy in
 * manjusitedevelopment `convex/lib/svOutcomeAnswers.ts`.
 */
object SvOutcomeAnswers {

    data class Option(val key: String, val label: String)

    val INCOME_RANGES = listOf(
        Option("below_25k", "Below ₹25,000"),
        Option("25k_50k", "₹25,000 – ₹50,000"),
        Option("50k_1l", "₹50,000 – ₹1,00,000"),
        Option("above_1l", "Above ₹1,00,000"),
    )

    /** Same keys as the Booking Follow Up "Preferred Budget" (SvFollowUpRules). */
    val BUDGETS = listOf(
        Option("below_10l", "Below 10 Lacs"),
        Option("10_20l", "10 to 20 Lacs"),
        Option("20_40l", "20 to 40 Lacs"),
        Option("above_40l", "Above 40 Lacs"),
    )

    val REPAYMENT_MODES = listOf(
        Option("home_loan", "Home loan"),
        Option("own_funds", "Own funds"),
        Option("home_loan_own_funds", "Home loan + own funds"),
    )

    val PROPERTY_TYPES = listOf(
        Option("villa", "Villa"),
        Option("plot", "Plot"),
    )

    val BOOKING_REASONS = listOf(
        Option("location", "Location"),
        Option("budget_fits", "Budget fits"),
        Option("liked_plot", "Liked the plot or facing"),
        Option("amenities", "Amenities"),
        Option("offer", "Offer or discount"),
        Option("loan_support", "Loan support"),
        Option("other", "Other"),
    )

    const val REMARKS_MAX = 1000
    const val OTHER_REASON_MAX = 200

    const val OUTCOME_BOOKING = "converted_to_booking"
    const val OUTCOME_FOLLOW_UP = "follow_up"

    data class Draft(
        val incomeRange: String? = null,
        val budgetPreferred: String? = null,
        val repaymentMode: String? = null,
        val propertyType: String? = null,
        val detailedRemarks: String = "",
        val bookingReasons: List<String> = emptyList(),
        val bookingReasonOther: String = "",
    )

    /** First problem to show, or null when the answers can be sent. */
    fun validate(outcome: String, draft: Draft): String? {
        if (draft.incomeRange.isNullOrBlank()) return "Choose the Income Range"
        if (draft.budgetPreferred.isNullOrBlank()) return "Choose the Budget Preferred"
        if (draft.repaymentMode.isNullOrBlank()) return "Choose the Repayment Mode"
        if (draft.propertyType.isNullOrBlank()) return "Choose Villa or Plot"
        val remarks = draft.detailedRemarks.trim()
        if (remarks.isEmpty()) return "Detailed Remarks are required"
        if (remarks.length > REMARKS_MAX) return "Detailed Remarks must be at most $REMARKS_MAX characters"
        if (outcome == OUTCOME_BOOKING) {
            if (draft.bookingReasons.isEmpty()) return "Choose at least one Reason for Booking"
            if ("other" in draft.bookingReasons) {
                val other = draft.bookingReasonOther.trim()
                if (other.isEmpty()) return "Type the other Reason for Booking"
                if (other.length > OTHER_REASON_MAX) {
                    return "The other Reason for Booking must be at most $OTHER_REASON_MAX characters"
                }
            }
        }
        return null
    }

    /** The `outcomeAnswers` object the server takes. */
    fun payload(outcome: String, draft: Draft): Map<String, Any> {
        val map = linkedMapOf<String, Any>(
            "incomeRange" to draft.incomeRange.orEmpty(),
            "budgetPreferred" to draft.budgetPreferred.orEmpty(),
            "repaymentMode" to draft.repaymentMode.orEmpty(),
            "propertyType" to draft.propertyType.orEmpty(),
            "detailedRemarks" to draft.detailedRemarks.trim(),
        )
        if (outcome == OUTCOME_BOOKING) {
            map["bookingReasons"] = draft.bookingReasons.distinct()
            if ("other" in draft.bookingReasons) map["bookingReasonOther"] = draft.bookingReasonOther.trim()
        }
        return map
    }
}
