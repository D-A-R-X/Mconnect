package com.manjugroups.m_connect.ui.marketing

import com.manjugroups.m_connect.network.GeoTrackApi
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/** The two SV Analysis routes: what the app sends and what it can parse. */
class SvAnalysisApiContractTest {

    private lateinit var server: MockWebServer
    private lateinit var api: GeoTrackApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = Retrofit.Builder().baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create()).build().create(GeoTrackApi::class.java)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun json(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    @Test
    fun `summary sends the day, leaves out all-projects, and parses a no-AVP row`() = runBlocking {
        server.enqueue(
            json(
                """{"success":true,"date":"2026-12-07","total":6,
                "counts":{"pending":0,"scheduled":5,"enroute":0,"onsite":0,"counselling":0,"completed":0,"cancelled":1},
                "avps":[{"avpKey":"k57abc","avpStaffId":"k57abc","name":"VENKATESH BABU","total":4,
                         "counts":{"pending":0,"scheduled":3,"enroute":0,"onsite":0,"counselling":0,"completed":0,"cancelled":1}},
                        {"avpKey":"none","avpStaffId":null,"name":"No AVP","total":2,
                         "counts":{"scheduled":2}}],
                "truncated":false}""",
            ),
        )
        val summary = api.getSvAnalysisSummary("Bearer fixture", "2026-12-07")
        val sent = server.takeRequest()
        assertEquals("GET", sent.method)
        assertEquals("/api/marketing/siteVisits/analysis/summary?date=2026-12-07", sent.path)
        assertEquals("Bearer fixture", sent.getHeader("Authorization"))

        assertEquals(true, summary.success)
        assertEquals(6, summary.total)
        assertEquals(5, SvAnalysisRules.count(summary.counts, SvAnalysisBucket.SCHEDULED))
        assertEquals(false, summary.truncated)
        val avps = summary.avps.orEmpty()
        assertEquals(listOf("k57abc", "none"), avps.map { SvAnalysisRules.avpKey(it) })
        assertNull(avps[1].avpStaffId)
        assertEquals("No AVP", SvAnalysisRules.avpName(avps[1]))
        assertEquals(listOf(SvAnalysisBucket.SCHEDULED to 2), SvAnalysisRules.chips(avps[1].counts))
    }

    @Test
    fun `summary sends the project when one is picked`() = runBlocking {
        server.enqueue(json("""{"success":true,"date":"2026-12-07","total":0,"counts":{},"avps":[],"truncated":true}"""))
        val summary = api.getSvAnalysisSummary("Bearer fixture", "2026-12-07", "proj1")
        assertEquals(
            "/api/marketing/siteVisits/analysis/summary?date=2026-12-07&projectId=proj1",
            server.takeRequest().path,
        )
        assertEquals(true, summary.truncated)
        assertTrue(summary.avps.orEmpty().isEmpty())
    }

    @Test
    fun `list sends exactly the tapped filters and parses null fields`() = runBlocking {
        server.enqueue(
            json(
                """{"success":true,"rows":[
                  {"id":"v1","kind":"visit","bucket":"scheduled","clientName":"NAGARAJ","mobileNumber":"8390644344",
                   "projectName":"GS - Vandalur, Mambakkam","scheduledDate":"2026-12-07","scheduledTime":"09:30",
                   "telecallerName":"YOGESHWARI JEYARAJ","avpName":"VENKATESH BABU","gmName":"AZEEM.MA"},
                  {"id":"h1","kind":"handoff","bucket":"pending","clientName":null,"mobileNumber":null,
                   "projectName":null,"scheduledDate":null,"scheduledTime":"02:00 pm","telecallerName":null,
                   "avpName":null,"gmName":null}],
                "total":5,"hasMore":true}""",
            ),
        )
        val query = SvAnalysisRules.listQuery(
            "2026-12-07", "proj1",
            SvAnalysisSelection.avpStatus("k57abc", "VENKATESH BABU", SvAnalysisBucket.SCHEDULED, 3),
        )
        val list = api.getSvAnalysisList(
            "Bearer fixture", query.date, query.projectId, query.bucket, query.avpKey, query.limit,
        )
        assertEquals(
            "/api/marketing/siteVisits/analysis/list?date=2026-12-07&projectId=proj1&bucket=scheduled&avpKey=k57abc&limit=50",
            server.takeRequest().path,
        )
        assertEquals(5, list.total)
        assertEquals(true, list.hasMore)
        val rows = list.rows.orEmpty()
        assertEquals(2, rows.size)
        assertEquals("Unknown customer", SvAnalysisRules.customerName(rows[1]))
        assertEquals("2:00 pm · Awaiting GM", SvAnalysisRules.contactLine(rows[1]))
        assertNull(SvAnalysisRules.peopleLine(rows[1]))
    }

    @Test
    fun `the Total card sends no bucket and no AVP`() = runBlocking {
        server.enqueue(json("""{"success":true,"rows":[],"total":0,"hasMore":false}"""))
        val query = SvAnalysisRules.listQuery("2026-12-07", null, SvAnalysisSelection.total(6), limit = 100)
        val list = api.getSvAnalysisList("Bearer fixture", query.date, query.projectId, query.bucket, query.avpKey, query.limit)
        assertEquals("/api/marketing/siteVisits/analysis/list?date=2026-12-07&limit=100", server.takeRequest().path)
        assertFalse(SvAnalysisRules.canLoadMore(list.hasMore, query.limit))
    }

    @Test
    fun `no access comes back as a 403 the screen can name`() = runBlocking {
        server.enqueue(json("""{"success":false,"error":"Forbidden"}""", code = 403))
        try {
            api.getSvAnalysisSummary("Bearer fixture", "2026-12-07")
            fail("expected HttpException")
        } catch (error: HttpException) {
            assertEquals(SvAnalysisRules.LoadError.NO_ACCESS, SvAnalysisRules.loadError(error.code()))
        }
    }
}
