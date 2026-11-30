package com.manjugroups.m_connect.telecaller.mywork

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** MMS read-only profile (web my-work-page.tsx profileSections) from leads/getPhoneTimeline. */
class LeadProfileTest {
    private fun parse(json: String) = LeadProfileSnapshot.parse(JsonParser.parseString(json))

    @Test fun staffSavedWinsThenAiThenLeadRow() {
        val p = parse(
            """{"mainLead":{"_id":"conv-1","coreLeadId":"core-1","contactName":"Lead Name","alternateNumber":"9000000001",
               "emailId":"a@b.co","clientCity":"Chennai","locationPreferred":"OMR","budget":"40-50L","projectName":"Manju Nagar",
               "manualProfile":{"profession":"Engineer","propertyInterest":{"type":"Villa"}}},
             "aggregatedProfile":{"profession":"Engineer","salaryRange":"10L","propertyInterest":{"type":"Villa","priceRangeLakhs":"60"}},
             "aiProfile":{"salaryRange":"10L","clientName":"AI Name","purchasePurpose":"Investment","propertyInterest":{"type":"Plot"}}}""",
        )!!
        assertEquals("core-1", p.leadId)
        assertEquals(ProfileValue("Engineer", ProfileValueOrigin.MANUAL), p.value("profession"))
        assertEquals(ProfileValue("10L", ProfileValueOrigin.AI), p.value("salaryRange"))
        assertEquals(ProfileValue("Investment", ProfileValueOrigin.AI), p.value("purchasePurpose"))
        assertEquals(ProfileValue("Villa", ProfileValueOrigin.MANUAL), p.value("propertyType"))
        assertEquals(ProfileValue("60", ProfileValueOrigin.SUGGESTED), p.value("budget"))
        assertEquals(ProfileValue("OMR", ProfileValueOrigin.LEAD), p.value("preferredLocations"))
        assertEquals(ProfileValue("AI Name", ProfileValueOrigin.AI), p.value("clientName"))
        assertEquals(ProfileValue("9000000001", ProfileValueOrigin.LEAD), p.value("alternateMobileNumber"))
        assertEquals("a@b.co", p.value("emailId").text)
        assertEquals("Chennai", p.value("clientCity").text)
        assertEquals("Manju Nagar", p.value("projectName").text)
        assertEquals(ProfileValueOrigin.EMPTY, p.value("pincode").origin)
    }

    @Test fun unknownAndMalformedAreNotShown() {
        val p = parse("""{"mainLead":{"_id":"conv-1","manualProfile":{"profession":"Unknown"}},"aiProfile":{"landmark":{"x":1}}}""")!!
        assertEquals("conv-1", p.leadId)
        assertEquals("", p.value("profession").text)
        assertEquals("", p.value("landmark").text)
        assertNull(parse("""{"mainLead":{"_id":"x"},"aggregatedProfile":"bad"}"""))
        assertNull(parse("""{"mainLead":{}}"""))
        assertNull(parse("""{"calls":[]}"""))
    }

    @Test fun webSectionsInOrder() {
        assertEquals(
            listOf("Contact", "Address", "Customer profile", "Property preferences"),
            LeadProfileSchema.fields.map { it.section }.distinct(),
        )
    }
}
