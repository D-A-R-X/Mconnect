package com.manjugroups.m_connect.ui.home

import java.util.Locale

/**
 * Booking form rules shared with the web booking page (booking-new-page.tsx),
 * kept pure so they can be unit tested.
 */
internal object BookingLayoutRules {
    /** Plot / unit type to the form's Property Type (web normalizePropertyType); null when unknown. */
    fun propertyType(raw: String?): String? =
        when (raw?.trim()?.lowercase(Locale.US)) {
            "plot", "plots", "plot only", "plots only", "plots_only" -> "Plot"
            "apartment", "flat", "flats" -> "Apartment"
            "villa" -> "Villa"
            "commercial" -> "Commercial"
            else -> null
        }

    /**
     * Server rule (bookings.create): no future booking date; older than 7 days
     * only for super admins ([oldestAllowedIso] null). Dates are yyyy-MM-dd.
     */
    fun bookingDateError(dateIso: String?, todayIso: String, oldestAllowedIso: String?): String? {
        if (dateIso.isNullOrBlank()) return null
        if (dateIso > todayIso) return "Booking date cannot be in the future"
        if (oldestAllowedIso != null && dateIso < oldestAllowedIso) {
            return "Booking date can only be today or within the last 7 days"
        }
        return null
    }
}
