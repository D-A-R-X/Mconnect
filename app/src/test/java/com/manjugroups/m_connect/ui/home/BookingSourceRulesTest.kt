package com.manjugroups.m_connect.ui.home

import com.manjugroups.m_connect.network.BookingOriginalStaffSeeds
import com.manjugroups.m_connect.network.BookingVisitSource
import com.manjugroups.m_connect.network.StaffData
import com.manjugroups.m_connect.ui.home.BookingSourceRules.AutoPrefill
import com.manjugroups.m_connect.ui.home.BookingSourceRules.OriginalStaffRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BookingSourceRulesTest {

    // ── Rule 1: Client Source list ─────────────────────────────────────────

    @Test
    fun clientSourceOptionsFallBackToTheStaticListWithClientPlace() {
        val fallback = BookingSourceRules.clientSourceOptions(null, null)
        assertTrue("Client Place (CP)" in fallback)
        assertEquals(BookingSourceRules.FALLBACK_CLIENT_SOURCES, fallback)
        assertEquals(fallback, BookingSourceRules.clientSourceOptions(emptyList(), ""))
    }

    @Test
    fun clientSourceOptionsUseTheServerListAndKeepTheCurrentValue() {
        val server = listOf("Direct / Walk-in", "OCT CAMPAIGN", "Reference")
        assertEquals(server, BookingSourceRules.clientSourceOptions(server, "reference"))
        assertEquals(
            server + "Legacy Expo",
            BookingSourceRules.clientSourceOptions(server, "Legacy Expo"),
        )
    }

    // ── Rule 6: campaign check ─────────────────────────────────────────────

    @Test
    fun campaignSourceMatchesTheWebRule() {
        val campaigns = listOf("Aayudha Puja OCT23")
        assertTrue(BookingSourceRules.isCampaignSource("Digital", emptyList()))
        assertTrue(BookingSourceRules.isCampaignSource("Diwali Campaign", emptyList()))
        assertTrue(BookingSourceRules.isCampaignSource("SMS", emptyList()))
        assertTrue(BookingSourceRules.isCampaignSource("TV Ads", emptyList()))
        assertTrue(BookingSourceRules.isCampaignSource("tv_ad", emptyList()))
        assertTrue(BookingSourceRules.isCampaignSource("Print / Paper Ads", emptyList()))
        assertTrue(BookingSourceRules.isCampaignSource("Branding", emptyList()))
        assertTrue(BookingSourceRules.isCampaignSource("aayudha puja oct23", campaigns))
        assertFalse(BookingSourceRules.isCampaignSource("Site Visit", campaigns))
        assertFalse(BookingSourceRules.isCampaignSource("Reference", campaigns))
        assertFalse(BookingSourceRules.isCampaignSource(null, campaigns))
        assertFalse(BookingSourceRules.isCampaignSource("  ", campaigns))
    }

    // ── Rule 3: "manual edit wins" ─────────────────────────────────────────

    @Test
    fun autoValuesReplaceEmptyInitialAndEarlierAutoValues() {
        val prefill = AutoPrefill()
        // Empty field.
        assertEquals("Site Visit", prefill.value("clientSource", "", "Site Visit", replaceInitial = true))
        // An earlier automatic value is replaced by a later lookup.
        assertEquals("Reference", prefill.value("clientSource", "Site Visit", "Reference", replaceInitial = true))
        // The form's initial value is replaced when replaceInitial is set...
        assertEquals("Ravi", prefill.value("clientSourceName", "Typed before", "Ravi", replaceInitial = true))
        // ...and kept otherwise (original staff slots).
        assertEquals("staff_1", prefill.value("bdo", "staff_1", "staff_2"))
    }

    @Test
    fun manualEditsAreNeverReplaced() {
        val prefill = AutoPrefill()
        prefill.value("clientSourceName", "", "Ravi", replaceInitial = true)
        prefill.markEdited("clientSourceName", "Kumar")
        assertTrue(prefill.isManual("clientSourceName"))
        assertEquals(
            "Kumar",
            prefill.value("clientSourceName", "Kumar", "Ravi", replaceInitial = true),
        )
        // Even a manual clear stays cleared.
        prefill.markEdited("clientSourceMobile", "")
        assertEquals("", prefill.value("clientSourceMobile", "", "9876543210", replaceInitial = true))
        assertEquals(listOf("clientSourceMobile", "clientSourceName"), prefill.manualKeys())
    }

    @Test
    fun aValueChangedOutsideTheLookupIsKept() {
        val prefill = AutoPrefill()
        prefill.value("clientSource", "", "Site Visit", replaceInitial = true)
        // The field no longer holds the automatic value (e.g. restored from a draft).
        assertEquals("Reference", prefill.value("clientSource", "Reference", "Digital", replaceInitial = true))
    }

    @Test
    fun aLowerPriorityFillDoesNotReplaceAVisitFill() {
        val prefill = AutoPrefill()
        prefill.value("gm", "", "gm_visit", AutoPrefill.PRIORITY_VISIT)
        assertEquals("gm_visit", prefill.value("gm", "gm_visit", "gm_lead", AutoPrefill.PRIORITY_LEAD))
        assertEquals("gm_new", prefill.value("gm", "gm_visit", "gm_new", AutoPrefill.PRIORITY_VISIT))
        prefill.clear()
        assertEquals(emptyList<String>(), prefill.manualKeys())
    }

    // ── Rule 3: mapping a lookup result ────────────────────────────────────

    @Test
    fun siteVisitSourceUsesTheSvNameAndMobile() {
        val fields = BookingSourceRules.sourceFields(
            BookingVisitSource(
                hasVisit = true,
                visitType = "site_visit",
                clientSource = "Site Visit",
                clientSourceName = "Lead name",
                clientSourceMobile = "9000000000",
                svName = "Ravi",
                svMobileNo = "9123456789",
                secondaryCampaign = "META",
            ),
        )
        assertEquals("Site Visit", fields.clientSource)
        assertEquals("Ravi", fields.clientSourceName)
        assertEquals("9123456789", fields.clientSourceMobile)
        assertEquals("META", fields.secondaryCampaign)
    }

    @Test
    fun siteVisitSourceWithoutSvDetailsFallsBackToTheSourceValues() {
        val fields = BookingSourceRules.sourceFields(
            BookingVisitSource(clientSource = "Site Visit", clientSourceName = "Lead", clientSourceMobile = "9000000000"),
        )
        assertEquals("Lead", fields.clientSourceName)
        assertEquals("9000000000", fields.clientSourceMobile)
    }

    @Test
    fun otherSourcesIgnoreTheSvDetails() {
        val fields = BookingSourceRules.sourceFields(
            BookingVisitSource(
                clientSource = "Reference",
                clientSourceName = "Referrer",
                svName = "Ravi",
                svMobileNo = "9123456789",
            ),
        )
        assertEquals("Referrer", fields.clientSourceName)
        assertEquals("", fields.clientSourceMobile)
        assertEquals("", fields.secondaryCampaign)
    }

    @Test
    fun againstSvOnlyForASiteVisit() {
        assertTrue(BookingSourceRules.isAgainstSiteVisit(BookingVisitSource(hasVisit = true, visitType = "site_visit")))
        assertFalse(BookingSourceRules.isAgainstSiteVisit(BookingVisitSource(hasVisit = true, visitType = "client_place_visit")))
        assertFalse(BookingSourceRules.isAgainstSiteVisit(BookingVisitSource(hasVisit = false, visitType = "lead_only")))
    }

    // ── Rule 4: SV mobile ──────────────────────────────────────────────────

    @Test
    fun svMobileDiffersOnlyWhenAgainstSvWithATenDigitOtherNumber() {
        assertEquals("9123456789", BookingSourceRules.svMobileDigits("+91 91234 56789", "Reference", ""))
        // A "Site Visit" source mobile stands in for an empty SV mobile.
        assertEquals("9123456789", BookingSourceRules.svMobileDigits("", "Site Visit", "9123456789"))
        assertEquals("", BookingSourceRules.svMobileDigits("", "Reference", "9123456789"))

        assertTrue(BookingSourceRules.isDifferentSvMobile(true, "9123456789", "9000000000"))
        assertFalse(BookingSourceRules.isDifferentSvMobile(false, "9123456789", "9000000000"))
        assertFalse(BookingSourceRules.isDifferentSvMobile(true, "9000000000", "9000000000"))
        assertFalse(BookingSourceRules.isDifferentSvMobile(true, "912345", "9000000000"))
    }

    @Test
    fun fitMobileKeepsTheLastTenDigits() {
        assertEquals("9123456789", BookingSourceRules.fitMobile("+919123456789"))
        assertEquals("9123456789", BookingSourceRules.fitMobile("9123456789"))
        assertEquals("", BookingSourceRules.fitMobile(""))
    }

    // ── Rule 5: lock ───────────────────────────────────────────────────────

    @Test
    fun clientSourceLocksForAVisitSourceExceptForSuperAdmin() {
        assertTrue(BookingSourceRules.isClientSourceLocked(true, false, null, isSuperAdmin = false))
        assertTrue(BookingSourceRules.isClientSourceLocked(false, true, null, isSuperAdmin = false))
        assertTrue(BookingSourceRules.isClientSourceLocked(false, false, "Site Visit", isSuperAdmin = false))
        assertFalse(BookingSourceRules.isClientSourceLocked(false, false, "", isSuperAdmin = false))
        assertFalse(BookingSourceRules.isClientSourceLocked(true, false, "Site Visit", isSuperAdmin = true))
        assertTrue(BookingSourceRules.isSuperAdmin("super-admin"))
        assertTrue(BookingSourceRules.isSuperAdmin(" Super_Admin "))
        assertFalse(BookingSourceRules.isSuperAdmin("admin"))
        assertFalse(BookingSourceRules.isSuperAdmin(null))
    }

    // ── Rule 7: approval gate ──────────────────────────────────────────────

    @Test
    fun approvalIsBlockedWhileTheLookupFailedOrRuns() {
        assertEquals(
            BookingSourceRules.LOOKUP_FAILED_MESSAGE,
            BookingSourceRules.approvalBlockMessage(true, false, lookupFailed = true, lookupRunning = true),
        )
        assertEquals(
            BookingSourceRules.LOOKUP_PENDING_MESSAGE,
            BookingSourceRules.approvalBlockMessage(true, false, lookupFailed = false, lookupRunning = true),
        )
        assertNull(BookingSourceRules.approvalBlockMessage(true, false, lookupFailed = false, lookupRunning = false))
        // Save Draft keeps working, and a mapped Internal Exchange is exempt.
        assertNull(BookingSourceRules.approvalBlockMessage(false, false, lookupFailed = true, lookupRunning = true))
        assertNull(BookingSourceRules.approvalBlockMessage(true, true, lookupFailed = true, lookupRunning = false))
    }

    // ── Rule 3: original staff from the reporting chain ────────────────────

    private fun staff(
        id: String,
        designation: String,
        department: String = "Sales & Marketing",
        reportingTo: String? = null,
        name: String = id,
    ) = StaffData(
        id = id,
        name = name,
        phone = null,
        role = null,
        designation = designation,
        status = "active",
        employeeId = null,
        department = department,
        reportingTo = reportingTo,
    )

    @Test
    fun emptySlotsAreFilledUpTheReportingChain() {
        val roster = listOf(
            staff("bdo1", "Business Development Executive", reportingTo = "sm1"),
            staff("sm1", "Senior Manager", reportingTo = "gm1"),
            staff("gm1", "General Manager", reportingTo = "avp1"),
            staff("avp1", "AVP - Sales"),
        )
        val defaults = BookingSourceRules.resolveOriginalStaffDefaults(
            roster,
            BookingOriginalStaffSeeds(bdo = "bdo1"),
        )
        assertEquals("bdo1", defaults[OriginalStaffRole.BDO])
        // BDO in Sales & Marketing is also eligible for the Telecaller slot.
        assertEquals("bdo1", defaults[OriginalStaffRole.TELECALLER])
        assertEquals("sm1", defaults[OriginalStaffRole.SENIOR_MANAGER])
        assertEquals("gm1", defaults[OriginalStaffRole.GM])
        assertEquals("avp1", defaults[OriginalStaffRole.AVP])
    }

    @Test
    fun seedsWinOverTheChainAndAnIneligibleTelecallerIsReplaced() {
        val roster = listOf(
            staff("tc1", "Accountant", department = "Finance", reportingTo = "sm1"),
            staff("sm1", "Senior Manager", reportingTo = "gm1"),
            staff("gm1", "General Manager"),
            staff("gm2", "General Manager"),
        )
        val defaults = BookingSourceRules.resolveOriginalStaffDefaults(
            roster,
            BookingOriginalStaffSeeds(gm = "gm2", telecaller = "tc1"),
        )
        assertEquals("gm2", defaults[OriginalStaffRole.GM])
        // tc1 is not eligible; the first eligible owner up its chain is used.
        assertEquals("sm1", defaults[OriginalStaffRole.TELECALLER])
        assertEquals("sm1", defaults[OriginalStaffRole.SENIOR_MANAGER])
        assertNull(defaults[OriginalStaffRole.AVP])
    }

    @Test
    fun theChainStopsOnCyclesAndUnknownStaff() {
        val roster = listOf(
            staff("a", "Executive", department = "Accounts", reportingTo = "b"),
            staff("b", "Executive", department = "Accounts", reportingTo = "a"),
        )
        val defaults = BookingSourceRules.resolveOriginalStaffDefaults(
            roster,
            BookingOriginalStaffSeeds(bdo = "missing", avp = "a"),
        )
        assertEquals("missing", defaults[OriginalStaffRole.BDO])
        assertEquals("a", defaults[OriginalStaffRole.AVP])
        assertNull(defaults[OriginalStaffRole.GM])
    }

    @Test
    fun designationMatchingFollowsTheWeb() {
        assertTrue(BookingSourceRules.matchesOriginalStaffRole(staff("x", "Assistant General Manager"), OriginalStaffRole.GM))
        assertFalse(BookingSourceRules.matchesOriginalStaffRole(staff("x", "Senior General Manager"), OriginalStaffRole.GM))
        assertFalse(BookingSourceRules.matchesOriginalStaffRole(staff("x", "Senior General Manager"), OriginalStaffRole.SENIOR_MANAGER))
        assertTrue(BookingSourceRules.matchesOriginalStaffRole(staff("x", "Sr. Manager"), OriginalStaffRole.SENIOR_MANAGER))
        assertFalse(BookingSourceRules.matchesOriginalStaffRole(staff("x", "Senior Business Development Executive"), OriginalStaffRole.BDO))
        assertTrue(BookingSourceRules.matchesOriginalStaffRole(staff("x", "Sales", name = "Rajan J"), OriginalStaffRole.AVP))
        assertTrue(
            BookingSourceRules.matchesOriginalStaffRole(
                staff("x", "Telecaller", department = "Telesales"),
                OriginalStaffRole.TELECALLER,
            ),
        )
        assertFalse(
            BookingSourceRules.matchesOriginalStaffRole(
                staff("x", "Telesales Manager", department = "Telesales"),
                OriginalStaffRole.TELECALLER,
            ),
        )
    }
}
