package com.manjugroups.m_connect.ui.marketing

import com.manjugroups.m_connect.network.MarketingProject
import com.manjugroups.m_connect.network.SvAnalysisAvp
import com.manjugroups.m_connect.network.SvAnalysisCounts
import com.manjugroups.m_connect.network.SvAnalysisRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SvAnalysisRulesTest {

    // ── Boxes and counts ──

    @Test
    fun `boxes follow the web order and server keys`() {
        assertEquals(
            listOf("pending", "scheduled", "enroute", "onsite", "counselling", "completed", "cancelled"),
            SvAnalysisBucket.entries.map { it.key },
        )
        assertEquals("Fixed (pending confirmation)", SvAnalysisBucket.PENDING.label)
        assertEquals("On counselling", SvAnalysisBucket.COUNSELLING.label)
        assertEquals(SvAnalysisBucket.ENROUTE, SvAnalysisBucket.fromKey(" EnRoute "))
        assertNull(SvAnalysisBucket.fromKey("postponed"))
        assertNull(SvAnalysisBucket.fromKey(null))
    }

    @Test
    fun `counts read per box, missing or negative read as zero`() {
        val counts = SvAnalysisCounts(pending = 2, scheduled = 5, cancelled = -1)
        assertEquals(2, SvAnalysisRules.count(counts, SvAnalysisBucket.PENDING))
        assertEquals(5, SvAnalysisRules.count(counts, SvAnalysisBucket.SCHEDULED))
        assertEquals(0, SvAnalysisRules.count(counts, SvAnalysisBucket.ONSITE))
        assertEquals(0, SvAnalysisRules.count(counts, SvAnalysisBucket.CANCELLED))
        assertEquals(0, SvAnalysisRules.count(null, SvAnalysisBucket.COMPLETED))
    }

    @Test
    fun `AVP chips are only the non-zero statuses, in box order`() {
        val chips = SvAnalysisRules.chips(SvAnalysisCounts(cancelled = 1, scheduled = 3, pending = 0))
        assertEquals(
            listOf(SvAnalysisBucket.SCHEDULED to 3, SvAnalysisBucket.CANCELLED to 1),
            chips,
        )
        assertEquals("Scheduled 3", SvAnalysisRules.chipText(SvAnalysisBucket.SCHEDULED, 3))
        assertEquals("Counselling 2", SvAnalysisRules.chipText(SvAnalysisBucket.COUNSELLING, 2))
        assertTrue(SvAnalysisRules.chips(null).isEmpty())
    }

    @Test
    fun `a zero count opens nothing, so it asks the server nothing`() {
        assertFalse(SvAnalysisRules.opensList(0))
        assertTrue(SvAnalysisRules.opensList(1))
    }

    @Test
    fun `AVP name and key fall back for SVs without an AVP`() {
        val none = SvAnalysisAvp(avpKey = "none", avpStaffId = null, name = null)
        assertEquals("No AVP", SvAnalysisRules.avpName(none))
        assertEquals("none", SvAnalysisRules.avpKey(none))
        assertEquals("none", SvAnalysisRules.avpKey(SvAnalysisAvp(avpKey = " ")))
        val avp = SvAnalysisAvp(avpKey = "k57abc", avpStaffId = "k57abc", name = " VENKATESH BABU ")
        assertEquals("VENKATESH BABU", SvAnalysisRules.avpName(avp))
        assertEquals("k57abc", SvAnalysisRules.avpKey(avp))
        assertEquals("Unknown AVP", SvAnalysisRules.avpName(SvAnalysisAvp(avpKey = "k1", avpStaffId = "k1")))
    }

    // ── Dates and times ──

    @Test
    fun `today is the India date even when UTC is still on the day before`() {
        // 2026-12-06T20:00:00Z is 2026-12-07 01:30 in India.
        assertEquals("2026-12-07", SvAnalysisRules.istToday(1_796_587_200_000L))
        // 2026-12-07T18:00:00Z is 23:30 the same day in India.
        assertEquals("2026-12-07", SvAnalysisRules.istToday(1_796_666_400_000L))
    }

    @Test
    fun `picker dates round-trip and display as dd-MM-yyyy`() {
        assertEquals("2026-12-07", SvAnalysisRules.pickerDate(2026, 11, 7))
        assertEquals("2027-01-01", SvAnalysisRules.pickerDate(2027, 0, 1))
        assertEquals(Triple(2026, 11, 7), SvAnalysisRules.pickerParts("2026-12-07"))
        assertNull(SvAnalysisRules.pickerParts("07-12-2026"))
        assertEquals("07-12-2026", SvAnalysisRules.displayDate("2026-12-07"))
        assertEquals("bad", SvAnalysisRules.displayDate("bad"))
    }

    @Test
    fun `times read the way the web shows them`() {
        assertEquals("9:30 am", SvAnalysisRules.formatTime("09:30"))
        assertEquals("3:00 pm", SvAnalysisRules.formatTime("15:00"))
        assertEquals("2:00 pm", SvAnalysisRules.formatTime("02:00 pm"))
        assertEquals("11:15 am", SvAnalysisRules.formatTime("11:15 AM"))
        assertEquals("2:00 pm", SvAnalysisRules.formatTime("2:00PM"))
        assertEquals("12:00 pm", SvAnalysisRules.formatTime("12:00"))
        assertEquals("12:15 am", SvAnalysisRules.formatTime("00:15"))
        assertEquals("6:45 pm", SvAnalysisRules.formatTime("18:45:00"))
        assertNull(SvAnalysisRules.formatTime(null))
        assertNull(SvAnalysisRules.formatTime("  "))
        // Unreadable values are shown as stored, never dropped.
        assertEquals("25:00", SvAnalysisRules.formatTime("25:00"))
        assertEquals("13:00 pm", SvAnalysisRules.formatTime("13:00 pm"))
        assertEquals("evening", SvAnalysisRules.formatTime("evening"))
    }

    // ── What a tap asks for ──

    @Test
    fun `each tap maps to the list query the web page sends`() {
        val status = SvAnalysisRules.listQuery(
            "2026-12-07", null, SvAnalysisSelection.status(SvAnalysisBucket.SCHEDULED, 5),
        )
        assertEquals(SvAnalysisListQuery("2026-12-07", null, "scheduled", null, 50), status)

        val total = SvAnalysisRules.listQuery("2026-12-07", "p1", SvAnalysisSelection.total(6))
        assertEquals(SvAnalysisListQuery("2026-12-07", "p1", null, null, 50), total)

        val chip = SvAnalysisRules.listQuery(
            "2026-12-07", "p1",
            SvAnalysisSelection.avpStatus("k57abc", "VENKATESH BABU", SvAnalysisBucket.CANCELLED, 1),
        )
        assertEquals(SvAnalysisListQuery("2026-12-07", "p1", "cancelled", "k57abc", 50), chip)

        val avpTotal = SvAnalysisRules.listQuery(
            "2026-12-07", " ", SvAnalysisSelection.avpTotal("none", "No AVP", 2), limit = 100,
        )
        assertEquals(SvAnalysisListQuery("2026-12-07", null, null, "none", 100), avpTotal)
    }

    @Test
    fun `load more adds 50 up to the server cap of 200`() {
        assertEquals(100, SvAnalysisRules.nextLimit(50))
        assertEquals(200, SvAnalysisRules.nextLimit(150))
        assertEquals(200, SvAnalysisRules.nextLimit(180))
        assertNull(SvAnalysisRules.nextLimit(200))
        assertTrue(SvAnalysisRules.canLoadMore(true, 150))
        assertFalse(SvAnalysisRules.canLoadMore(true, 200))
        assertFalse(SvAnalysisRules.canLoadMore(false, 50))
        assertFalse(SvAnalysisRules.canLoadMore(null, 50))
        assertEquals(200, SvAnalysisRules.listQuery("2026-12-07", null, SvAnalysisSelection.total(1), 999).limit)
    }

    @Test
    fun `sheet titles name the AVP, the status and the count`() {
        assertEquals("All SVs · 6", SvAnalysisRules.sheetTitle(SvAnalysisSelection.total(6), 6))
        assertEquals(
            "Scheduled · 5 SVs",
            SvAnalysisRules.sheetTitle(SvAnalysisSelection.status(SvAnalysisBucket.SCHEDULED, 5), 5),
        )
        assertEquals(
            "Fixed · 1 SV",
            SvAnalysisRules.sheetTitle(SvAnalysisSelection.status(SvAnalysisBucket.PENDING, 1), 1),
        )
        assertEquals(
            "VENKATESH BABU · Scheduled · 3 SVs",
            SvAnalysisRules.sheetTitle(
                SvAnalysisSelection.avpStatus("k57abc", "VENKATESH BABU", SvAnalysisBucket.SCHEDULED, 3), 3,
            ),
        )
        assertEquals(
            "VENKATESH BABU · All · 4 SVs",
            SvAnalysisRules.sheetTitle(SvAnalysisSelection.avpTotal("k57abc", "VENKATESH BABU", 4), 4),
        )
        assertEquals("07-12-2026 · All projects", SvAnalysisRules.sheetSubtitle("2026-12-07", null))
        assertEquals("07-12-2026 · GS - Vandalur", SvAnalysisRules.sheetSubtitle("2026-12-07", "GS - Vandalur"))
    }

    // ── One row ──

    @Test
    fun `a full row reads as four lines`() {
        val row = SvAnalysisRow(
            id = "r1", kind = "visit", bucket = "scheduled", clientName = "NAGARAJ",
            mobileNumber = "8390644344", projectName = "GS - Vandalur, Mambakkam",
            scheduledDate = "2026-12-07", scheduledTime = "09:30",
            telecallerName = "YOGESHWARI JEYARAJ", avpName = "VENKATESH BABU", gmName = "AZEEM.MA",
        )
        assertEquals("NAGARAJ", SvAnalysisRules.customerName(row))
        assertEquals(SvAnalysisBucket.SCHEDULED, SvAnalysisRules.rowBucket(row))
        assertEquals("8390644344 · 9:30 am", SvAnalysisRules.contactLine(row))
        assertEquals("GS - Vandalur, Mambakkam", SvAnalysisRules.projectLine(row))
        assertEquals("TC: YOGESHWARI JEYARAJ · AVP: VENKATESH BABU · GM: AZEEM.MA", SvAnalysisRules.peopleLine(row))
    }

    @Test
    fun `missing row fields are skipped, never shown as null`() {
        val row = SvAnalysisRow(id = "r2", kind = "handoff", bucket = "pending", avpName = " ", gmName = "AZEEM.MA")
        assertEquals("Unknown customer", SvAnalysisRules.customerName(row))
        assertEquals("Awaiting GM", SvAnalysisRules.contactLine(row))
        assertNull(SvAnalysisRules.projectLine(row))
        assertEquals("GM: AZEEM.MA", SvAnalysisRules.peopleLine(row))

        val bare = SvAnalysisRow(id = "r3", kind = "visit", bucket = "odd")
        assertNull(SvAnalysisRules.contactLine(bare))
        assertNull(SvAnalysisRules.peopleLine(bare))
        assertNull(SvAnalysisRules.rowBucket(bare))
    }

    // ── Errors ──

    @Test
    fun `errors map to session, no access, or pull to refresh`() {
        assertEquals(SvAnalysisRules.LoadError.SESSION, SvAnalysisRules.loadError(401))
        assertEquals(SvAnalysisRules.LoadError.NO_ACCESS, SvAnalysisRules.loadError(403))
        assertEquals(SvAnalysisRules.LoadError.FAILED, SvAnalysisRules.loadError(400))
        assertEquals(SvAnalysisRules.LoadError.FAILED, SvAnalysisRules.loadError(503))
        assertEquals(SvAnalysisRules.LoadError.FAILED, SvAnalysisRules.loadError(null))
    }

    // ── Filters and cache ──

    @Test
    fun `projects sort by name, unnamed last, blank ids dropped`() {
        val sorted = SvAnalysisRules.sortProjects(
            listOf(
                MarketingProject(id = "3", name = "zeta"),
                MarketingProject(id = "4", name = null),
                MarketingProject(id = "1", name = "Alpha"),
                MarketingProject(id = " ", name = "Ghost"),
                MarketingProject(id = "2", name = "beta"),
            ),
        )
        assertEquals(listOf("1", "2", "3", "4"), sorted.map { it.id })
        assertEquals("Unnamed project", SvAnalysisRules.projectLabel(sorted.last()))
    }

    @Test
    fun `the project list is reused for half an hour`() {
        val now = 10_000_000L
        assertTrue(SvAnalysisRules.projectsFresh(now - 60_000L, now))
        assertFalse(SvAnalysisRules.projectsFresh(now - SvAnalysisRules.PROJECTS_TTL_MS, now))
        assertFalse(SvAnalysisRules.projectsFresh(now + 1_000L, now)) // clock went back
        assertFalse(SvAnalysisRules.projectsFresh(0L, now))
    }

    @Test
    fun `cache keys separate staff, day and project`() {
        assertEquals("s1|2026-12-07|", SvAnalysisRules.summaryKey("s1", "2026-12-07", null))
        assertEquals("s1|2026-12-07|p1", SvAnalysisRules.summaryKey("s1", "2026-12-07", "p1"))
        assertFalse(
            SvAnalysisRules.summaryKey("s1", "2026-12-07", null) ==
                SvAnalysisRules.summaryKey("s2", "2026-12-07", null),
        )
    }

    @Test
    fun `the memo keeps the most recently used entries`() {
        val memo = SvAnalysisMemo<String>(maxEntries = 2)
        memo.put("a", "A")
        memo.put("b", "B")
        assertEquals("A", memo.get("a")) // touch a, so b is now the oldest
        memo.put("c", "C")
        assertEquals(2, memo.size())
        assertNull(memo.get("b"))
        assertEquals("A", memo.get("a"))
        assertEquals("C", memo.get("c"))
        memo.put("a", "A2")
        assertEquals("A2", memo.get("a"))
    }
}
