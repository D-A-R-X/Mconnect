package com.manjugroups.m_connect.ui.home

import com.manjugroups.m_connect.network.BookingGmTemplateRule
import com.manjugroups.m_connect.network.BookingOriginalStaffSeeds
import com.manjugroups.m_connect.network.BookingVisitSource
import com.manjugroups.m_connect.network.StaffData
import java.util.Locale

/**
 * Booking source auto-mapping, ported from the web booking form
 * (features/marketing/pages/booking-new-page.tsx, lib/booking-source-prefill.ts,
 * lib/booking-original-staff.ts). Kept pure so it can be unit tested.
 */
internal object BookingSourceRules {
    const val SITE_VISIT_SOURCE = "Site Visit"
    const val VISIT_TYPE_SITE_VISIT = "site_visit"

    const val LOOKUP_FAILED_MESSAGE =
        "Visit/source lookup failed. Retry it before sending the booking for approval."
    const val LOOKUP_PENDING_MESSAGE = "Please wait for the visit/source lookup to finish."

    /** The app's Client Source list before the server list, plus "Client Place (CP)". */
    val FALLBACK_CLIENT_SOURCES = listOf(
        "Direct / Walk-in",
        "Reference",
        "Channel Partner",
        "Site Visit",
        "Client Place (CP)",
        "Online / Social Media",
        "Other",
    )

    /** Web "Platform / Secondary" datalist. */
    val SECONDARY_CAMPAIGN_SUGGESTIONS = listOf(
        "META", "GOOGLE", "WHATSAPP", "FLEX", "COMMUNICATION", "KTV", "COLOURS TV", "NEWSPAPER",
    )

    private val FIXED_CAMPAIGN_SOURCES =
        setOf("sms", "branding", "tv ads", "tv_ad", "print / paper ads", "print")

    /** Server list when loaded, else the fallback; the current value is always kept. */
    fun clientSourceOptions(loaded: List<String>?, current: String?): List<String> {
        val base = loaded?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() } ?: FALLBACK_CLIENT_SOURCES
        val value = current?.trim().orEmpty()
        if (value.isEmpty() || base.any { it.equals(value, ignoreCase = true) }) return base
        return base + value
    }

    /** Web isCampaignClientSource. */
    fun isCampaignSource(source: String?, campaignOptions: List<String>): Boolean {
        val s = source?.trim()?.lowercase(Locale.US).orEmpty()
        if (s.isEmpty()) return false
        return s.contains("digital") ||
            s.contains("campaign") ||
            s in FIXED_CAMPAIGN_SOURCES ||
            campaignOptions.any { it.lowercase(Locale.US) == s }
    }

    /**
     * Super Admin by role. The session's blanket isAdmin flag is not used: on
     * mobile it is set for many non-admin roles (see SessionManager).
     */
    fun isSuperAdmin(role: String?): Boolean {
        val r = role?.trim()?.lowercase(Locale.US).orEmpty()
        return r == "super-admin" || r == "super_admin" || r == "superadmin"
    }

    /** Fits a mobile into the form's 10-character fields without cutting off its last digits. */
    fun fitMobile(raw: String): String = if (raw.length <= 10) raw else lastTenDigits(raw)

    /** Rule 5: the four Client Source fields are read-only when the source came from a visit. */
    fun isClientSourceLocked(
        openedFromVisit: Boolean,
        linkedLeadPassedIn: Boolean,
        lookupClientSource: String?,
        isSuperAdmin: Boolean,
    ): Boolean {
        val fromVisit = openedFromVisit || linkedLeadPassedIn || !lookupClientSource.isNullOrBlank()
        return fromVisit && !isSuperAdmin
    }

    fun lastTenDigits(raw: CharSequence?): String =
        raw?.filter(Char::isDigit)?.toString().orEmpty().takeLast(10)

    /** Web svMobileDigits: the SV mobile, else the source mobile for a "Site Visit" source. */
    fun svMobileDigits(svMobile: String?, clientSource: String?, clientSourceMobile: String?): String {
        val raw = svMobile?.takeIf { it.isNotEmpty() }
            ?: if (clientSource == SITE_VISIT_SOURCE) clientSourceMobile.orEmpty() else ""
        return lastTenDigits(raw)
    }

    /** Rule 4: a second lookup runs on the SV mobile when it differs from the customer's. */
    fun isDifferentSvMobile(isAgainstSv: Boolean, svDigits: String, customerDigits: String): Boolean =
        isAgainstSv && svDigits.length == 10 && svDigits != customerDigits

    data class SourceFields(
        val clientSource: String,
        val clientSourceName: String,
        val clientSourceMobile: String,
        val secondaryCampaign: String,
    )

    /** Rule 3: the four Client Source values a lookup result maps to. */
    fun sourceFields(source: BookingVisitSource): SourceFields {
        val isSiteVisit = source.clientSource == SITE_VISIT_SOURCE
        return SourceFields(
            clientSource = source.clientSource.orEmpty(),
            clientSourceName = (if (isSiteVisit) source.svName?.takeIf { it.isNotEmpty() } else null)
                ?: source.clientSourceName.orEmpty(),
            clientSourceMobile = (if (isSiteVisit) source.svMobileNo?.takeIf { it.isNotEmpty() } else null)
                ?: source.clientSourceMobile.orEmpty(),
            secondaryCampaign = source.secondaryCampaign.orEmpty(),
        )
    }

    fun isAgainstSiteVisit(source: BookingVisitSource): Boolean =
        source.hasVisit && source.visitType == VISIT_TYPE_SITE_VISIT

    /** Rule 7: what blocks Send for approval (drafts are never blocked). */
    fun approvalBlockMessage(
        sendingForApproval: Boolean,
        mappedInternalExchange: Boolean,
        lookupFailed: Boolean,
        lookupRunning: Boolean,
    ): String? {
        if (!sendingForApproval || mappedInternalExchange) return null
        if (lookupFailed) return LOOKUP_FAILED_MESSAGE
        if (lookupRunning) return LOOKUP_PENDING_MESSAGE
        return null
    }

    /**
     * Web lib/booking-source-prefill.ts: remembers which values were filled
     * automatically so a later lookup replaces only those. A manual edit
     * always wins over later reads.
     */
    class AutoPrefill {
        private data class Entry(val value: String, val priority: Int)

        private val entries = mutableMapOf<String, Entry>()

        fun markEdited(key: String, value: String) {
            entries[key] = Entry(value, PRIORITY_MANUAL)
        }

        fun isManual(key: String): Boolean = entries[key]?.priority == PRIORITY_MANUAL

        /** Web bookingPrefillValue: the value the field should hold now. */
        fun value(
            key: String,
            current: String,
            incoming: String,
            priority: Int = PRIORITY_LEAD,
            replaceInitial: Boolean = false,
        ): String {
            val last = entries[key]
            if (last != null && (current != last.value || priority < last.priority)) return current
            if (last == null && current.isNotEmpty() && !replaceInitial) return current
            entries[key] = Entry(incoming, priority)
            return incoming
        }

        /** Keys the user edited by hand, for the booking draft. */
        fun manualKeys(): List<String> =
            entries.filterValues { it.priority == PRIORITY_MANUAL }.keys.sorted()

        fun clear() = entries.clear()

        companion object {
            const val PRIORITY_LEAD = 0
            const val PRIORITY_VISIT = 1
            const val PRIORITY_MANUAL = 3
        }
    }

    // ── Original staff (web lib/booking-original-staff.ts) ─────────────────

    enum class OriginalStaffRole(val key: String) {
        AVP("avp"), GM("gm"), SENIOR_MANAGER("seniorManager"), BDO("bdo"), TELECALLER("telecaller"),
    }

    private fun designationOf(staff: StaffData): String =
        staff.designation?.trim()?.lowercase(Locale.US).orEmpty()

    private fun has(pattern: String, text: String): Boolean = Regex(pattern).containsMatchIn(text)

    private fun isGeneralManagerDesignation(d: String): Boolean {
        if (has("""assistant\s+general\s+manager|asst\.?\s*general\s+manager|\bagm\b""", d)) return true
        if (has("""senior\s+general\s+manager|\bsgm\b""", d)) return false
        return has("""\bgm\b|general\s+manager""", d)
    }

    private fun isSeniorManagerDesignation(d: String): Boolean =
        has("""senior\s+manager|\bsr\.?\s*manager\b""", d) && !has("""senior\s+general""", d)

    private fun isAvpDesignation(d: String): Boolean =
        has("""\bavp\b|assistant\s+vice\s+president|vice\s+president|\bvp\b""", d)

    private val BOOKING_AVP_NAME_KEYS = setOf("RAJANJ", "SANGEETHAV", "VENKATESHBABU")

    private fun isAllowedBookingAvp(staff: StaffData): Boolean {
        val nameKey = staff.name.orEmpty().uppercase(Locale.US).replace(Regex("[^A-Z0-9]"), "")
        return nameKey in BOOKING_AVP_NAME_KEYS
    }

    private fun isBookingSalesMarketingDepartment(department: String): Boolean =
        department == "sales" ||
            department == "marketing" ||
            department.contains("sales & marketing") ||
            department.contains("sales and marketing") ||
            department.contains("sales/marketing")

    private fun isBdoDesignation(d: String): Boolean {
        if (has("""senior\s+business\s+development\s+executive""", d)) return false
        return has("""\bbdo\b|business\s+development\s+executive""", d)
    }

    private fun isManagerOrSeniorManagerDesignation(d: String): Boolean {
        if (has("""general\s+manager|\b(?:agm|dgm|gm|sgm)\b""", d) || isAvpDesignation(d)) return false
        if (has("""assistant\s+manager|asst\.?\s*manager""", d)) return false
        return isSeniorManagerDesignation(d) || has("""\bmanager\b""", d)
    }

    private fun isBookingTelecallerPickerDesignation(d: String): Boolean =
        isBdoDesignation(d) || isManagerOrSeniorManagerDesignation(d)

    private fun isTelesalesLmoDesignation(d: String): Boolean {
        val isLmo = d == "lmo" ||
            has("""\blme\b""", d) ||
            d.contains("lead management") ||
            d.contains("telecaller") ||
            d.contains("telesales") ||
            d.contains("executive")
        val isLeadership = d.contains("manager") ||
            d.contains("supervisor") ||
            has("""\btl\b""", d) ||
            d.contains("team leader")
        return isLmo && !isLeadership
    }

    private fun isTelesalesLmoDepartment(department: String): Boolean =
        department.contains("telesales") ||
            department.contains("telecalling") ||
            department.contains("lead management")

    private fun isChannelPartnerDepartment(department: String): Boolean =
        department == "channel partner" || department.contains("channel partner")

    /** Web matchesOriginalStaffRole. */
    fun matchesOriginalStaffRole(staff: StaffData, role: OriginalStaffRole): Boolean {
        val d = designationOf(staff)
        val dept = staff.department?.trim()?.lowercase(Locale.US).orEmpty()
        return when (role) {
            OriginalStaffRole.AVP -> isAllowedBookingAvp(staff) || isAvpDesignation(d)
            OriginalStaffRole.GM -> isGeneralManagerDesignation(d)
            OriginalStaffRole.SENIOR_MANAGER -> isSeniorManagerDesignation(d)
            OriginalStaffRole.BDO -> isBdoDesignation(d)
            OriginalStaffRole.TELECALLER ->
                (isBookingSalesMarketingDepartment(dept) && isBookingTelecallerPickerDesignation(d)) ||
                    ((isTelesalesLmoDepartment(dept) || isChannelPartnerDepartment(dept)) &&
                        isTelesalesLmoDesignation(d))
        }
    }

    private fun reportingToOf(staff: StaffData): String? =
        staff.reportingToId?.takeIf { it.isNotBlank() } ?: staff.reportingTo?.takeIf { it.isNotBlank() }

    /**
     * Web resolveOriginalStaffDefaults: keep the seeds, then fill the empty
     * slots by walking each seed's reportingTo chain (seed order bdo,
     * telecaller, seniorManager, gm, avp; up to 12 steps; first match wins).
     */
    fun resolveOriginalStaffDefaults(
        staffList: List<StaffData>,
        seeds: BookingOriginalStaffSeeds,
        gmTemplateRule: BookingGmTemplateRule? = null,
    ): Map<OriginalStaffRole, String> {
        val staffById = staffList.filter { !it.id.isNullOrBlank() }.associateBy { it.id!! }
        // With the rule (web parity) the chain's GM is the first person on the
        // GM template; AVP-template staff are offered in the GM picker but are
        // never auto-filled as GM. Without it (not loaded), the old
        // designation match is kept.
        val gmKindOf = gmTemplateRule?.let(::gmTemplateKindMatcher)
        fun matchesChainRole(staff: StaffData, role: OriginalStaffRole): Boolean =
            if (role == OriginalStaffRole.GM && gmKindOf != null) {
                gmKindOf(staff) == GM_TEMPLATE_KIND_GM
            } else {
                matchesOriginalStaffRole(staff, role)
            }
        fun seed(value: String?) = value?.takeIf { it.isNotBlank() }
        val telecallerSeed = seed(seeds.telecaller)?.let { staffById[it] }
        val defaults = mutableMapOf<OriginalStaffRole, String>()
        seed(seeds.avp)?.let { defaults[OriginalStaffRole.AVP] = it }
        seed(seeds.gm)?.let { defaults[OriginalStaffRole.GM] = it }
        seed(seeds.seniorManager)?.let { defaults[OriginalStaffRole.SENIOR_MANAGER] = it }
        seed(seeds.bdo)?.let { defaults[OriginalStaffRole.BDO] = it }
        // Keep an eligible source owner; an ineligible one is replaced from the chain.
        if (telecallerSeed != null && matchesOriginalStaffRole(telecallerSeed, OriginalStaffRole.TELECALLER)) {
            defaults[OriginalStaffRole.TELECALLER] = seeds.telecaller!!
        }
        val seedIds = listOf(seeds.bdo, seeds.telecaller, seeds.seniorManager, seeds.gm, seeds.avp)
            .mapNotNull(::seed)
        val chainOrder = listOf(
            OriginalStaffRole.TELECALLER,
            OriginalStaffRole.BDO,
            OriginalStaffRole.SENIOR_MANAGER,
            OriginalStaffRole.GM,
            OriginalStaffRole.AVP,
        )
        for (seedId in seedIds) {
            var cursor: String? = seedId
            val seen = mutableSetOf<String>()
            var depth = 0
            while (cursor != null && cursor !in seen && depth < 12) {
                seen += cursor
                val staff = staffById[cursor] ?: break
                for (role in chainOrder) {
                    if (role !in defaults && matchesChainRole(staff, role)) {
                        defaults[role] = cursor
                    }
                }
                cursor = reportingToOf(staff)
                depth += 1
            }
        }
        return defaults
    }

    const val GM_TEMPLATE_KIND_GM = "gm"

    // Same normalisation as the web normalizeIamLookupText.
    private fun normalizeIamLookupText(value: String?): String =
        value.orEmpty().lowercase(Locale.US).trim().replace(Regex("""\s+"""), " ")

    /**
     * Web createBookingGmTemplateMatcher: which booking GM template ("gm" or
     * "avp"), if any, a staff member effectively has. The template set on the
     * staff row wins; otherwise their designation's template (the one for their
     * department when the designation exists in several).
     */
    fun gmTemplateKindMatcher(rule: BookingGmTemplateRule): (StaffData) -> String? {
        val kindByTemplateId = rule.templates.orEmpty()
            .mapNotNull { template -> template.id?.let { id -> id to template.kind } }
            .toMap()
        val designationByName = rule.designations.orEmpty()
            .filter { it.name != null }
            .associateBy { it.name!! }
        return { staff ->
            val templateId = staff.iamTemplateId
            if (templateId != null) {
                kindByTemplateId[templateId]
            } else {
                val designation = designationByName[normalizeIamLookupText(staff.designation)]
                if (designation == null) {
                    null
                } else {
                    val department = normalizeIamLookupText(staff.department)
                    val match = department.takeIf { it.isNotEmpty() }?.let { dept ->
                        designation.departments.orEmpty().firstOrNull { it.department == dept }
                    }
                    if (match != null) match.kind else designation.kind
                }
            }
        }
    }

    /**
     * Web buildOriginalStaffSelectItems("gm"): the General Manager picker lists
     * staff on the GM or AVP IAM template, by name. Without the rule (it could
     * not be loaded) every staff member is listed, as before.
     */
    fun gmPickerStaff(staff: List<StaffData>, rule: BookingGmTemplateRule?): List<StaffData> {
        if (rule == null) return staff
        val kindOf = gmTemplateKindMatcher(rule)
        return staff
            .filter { (it.status.isNullOrEmpty() || it.status == "active") && kindOf(it) != null }
            .sortedBy { (it.name ?: it.id.orEmpty()).lowercase(Locale.US) }
    }
}
