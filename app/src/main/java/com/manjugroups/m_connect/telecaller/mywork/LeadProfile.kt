package com.manjugroups.m_connect.telecaller.mywork

import com.google.gson.JsonElement
import com.google.gson.JsonObject

/*
 * MMS lead profile for the customer screen's Profile tab (READ-ONLY).
 *
 * Airix's Profile tab is a healthcare schema with a safe-save editor (AX-314/315,
 * not in MMS core). MMS shows the same card, filled from the existing
 * leads/getPhoneTimeline reply (mainLead + aggregatedProfile + aiProfile), with
 * the MMS web's sections and labels (my-work-page.tsx profileSections). There is
 * no edit or save path here.
 */

enum class ProfileValueOrigin { MANUAL, AI, SUGGESTED, LEAD, EMPTY }
data class ProfileValue(val text: String, val origin: ProfileValueOrigin)
data class LeadProfileField(val key: String, val label: String, val section: String)

class LeadProfileSnapshot private constructor(
    val leadId: String,
    private val values: Map<String, ProfileValue>,
) {
    fun value(key: String): ProfileValue = values[key] ?: ProfileValue("", ProfileValueOrigin.EMPTY)
    override fun equals(other: Any?) = other is LeadProfileSnapshot && leadId == other.leadId && values == other.values
    override fun hashCode() = 31 * leadId.hashCode() + values.hashCode()
    override fun toString() = "LeadProfileSnapshot(redacted)"

    companion object {
        fun parse(element: JsonElement?): LeadProfileSnapshot? {
            val root = element?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val lead = root.obj("mainLead") ?: return null
            val id = text(lead.get("coreLeadId")).ifEmpty { text(lead.get("_id")) }
            if (id.isEmpty()) return null
            for ((owner, key) in listOf(lead to "manualProfile", root to "aggregatedProfile", root to "aiProfile")) {
                val raw = owner.get(key)
                if (raw != null && !raw.isJsonNull && !raw.isJsonObject) return null
            }
            val manual = lead.obj("manualProfile") ?: JsonObject()
            val aggregate = root.obj("aggregatedProfile") ?: JsonObject()
            val ai = root.obj("aiProfile") ?: JsonObject()
            val values = linkedMapOf<String, ProfileValue>()
            for (field in LeadProfileSchema.fields) {
                values[field.key] = resolve(field.key, lead, manual, aggregate, ai)
            }
            return LeadProfileSnapshot(id, values)
        }

        /** web profileDraftFrom: staff-saved profile first, then the AI profile, then the lead row. */
        private fun resolve(key: String, lead: JsonObject, manual: JsonObject, aggregate: JsonObject, ai: JsonObject): ProfileValue {
            fun interest(o: JsonObject, k: String) = text(o.obj("propertyInterest")?.get(k))
            fun pick(saved: String, aggregated: String, aiText: String, fallback: String): ProfileValue = when {
                saved.isNotEmpty() -> ProfileValue(saved, ProfileValueOrigin.MANUAL)
                aggregated.isNotEmpty() -> ProfileValue(aggregated, if (aggregated == aiText) ProfileValueOrigin.AI else ProfileValueOrigin.SUGGESTED)
                aiText.isNotEmpty() -> ProfileValue(aiText, ProfileValueOrigin.AI)
                fallback.isNotEmpty() -> ProfileValue(fallback, ProfileValueOrigin.LEAD)
                else -> ProfileValue("", ProfileValueOrigin.EMPTY)
            }
            return when (key) {
                // Lead-row fields (the web reads them from the lead, not the profile).
                "emailId", "clientCity", "projectName" -> pick("", "", "", text(lead.get(key)))
                "propertyType" -> pick(
                    interest(manual, "type").ifEmpty { text(manual.get("propertyType")) },
                    interest(aggregate, "type").ifEmpty { text(aggregate.get("propertyType")) },
                    interest(ai, "type").ifEmpty { text(ai.get("propertyType")) },
                    "",
                )
                "preferredLocations" -> pick(interest(manual, "location"), interest(aggregate, "location"), interest(ai, "location"), text(lead.get("locationPreferred")))
                "budget" -> pick(interest(manual, "priceRangeLakhs"), interest(aggregate, "priceRangeLakhs"), interest(ai, "priceRangeLakhs"), text(lead.get("budget")))
                "preferredExtent" -> pick(interest(manual, "extentInSqft"), interest(aggregate, "extentInSqft"), interest(ai, "extentInSqft"), "")
                "clientName" -> pick(text(manual.get(key)), text(aggregate.get(key)), text(ai.get(key)), text(lead.get("contactName")))
                "alternateMobileNumber" -> pick(text(manual.get(key)), text(aggregate.get(key)), text(ai.get(key)), text(lead.get("alternateNumber")))
                else -> pick(text(manual.get(key)), text(aggregate.get(key)), text(ai.get(key)), "")
            }
        }

        private fun JsonObject.obj(key: String): JsonObject? = get(key)?.takeIf { it.isJsonObject }?.asJsonObject

        private fun text(raw: JsonElement?): String {
            if (raw?.isJsonPrimitive != true) return ""
            val primitive = raw.asJsonPrimitive
            if (!primitive.isString && !primitive.isNumber) return ""
            return primitive.asString.trim().takeUnless { it.equals("unknown", true) }.orEmpty()
        }
    }
}

/** MMS web profile sections and labels (my-work-page.tsx profileSections). */
object LeadProfileSchema {
    val fields = listOf(
        LeadProfileField("clientName", "Canonical customer name", "Contact"),
        LeadProfileField("alternateMobileNumber", "Alternate mobile", "Contact"),
        LeadProfileField("emailId", "Email", "Contact"),
        LeadProfileField("doorNo", "Door / plot no.", "Address"),
        LeadProfileField("address", "Address", "Address"),
        LeadProfileField("landmark", "Landmark", "Address"),
        LeadProfileField("clientCity", "City", "Address"),
        LeadProfileField("district", "District", "Address"),
        LeadProfileField("state", "State", "Address"),
        LeadProfileField("pincode", "Pincode", "Address"),
        LeadProfileField("profession", "Profession", "Customer profile"),
        LeadProfileField("salaryRange", "Salary / income", "Customer profile"),
        LeadProfileField("purchasePurpose", "Purchase purpose", "Customer profile"),
        LeadProfileField("fundingPlan", "Payment preference", "Customer profile"),
        LeadProfileField("propertyType", "Property type", "Property preferences"),
        LeadProfileField("preferredLocations", "Preferred locations", "Property preferences"),
        LeadProfileField("budget", "Budget", "Property preferences"),
        LeadProfileField("preferredExtent", "Preferred extent", "Property preferences"),
        LeadProfileField("timeToDecision", "Decision timeline", "Property preferences"),
        LeadProfileField("projectName", "Project", "Property preferences"),
    )
}
