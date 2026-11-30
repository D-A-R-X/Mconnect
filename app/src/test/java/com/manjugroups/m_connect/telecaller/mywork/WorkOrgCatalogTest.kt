package com.manjugroups.m_connect.telecaller.mywork

import org.junit.Assert.*
import org.junit.Test

class WorkOrgCatalogTest {
    // MMS: Airix App users wire models are not ported; the org-type catalogue models are kept.
    @Test fun orgCatalogueWireModelsHaveExplicitStableFields() {
        val models = listOf(WorkOrgOption::class.java, WorkFilterOptions::class.java, WorkFilterOptionsResponse::class.java)
        for (model in models) for (field in model.declaredFields.filter { !it.isSynthetic && !java.lang.reflect.Modifier.isStatic(it.modifiers) }) {
            assertNotNull("Explicit wire name: ${model.simpleName}.${field.name}", field.getAnnotation(com.google.gson.annotations.SerializedName::class.java))
        }
        val options = com.google.gson.Gson().fromJson("""{"success":true,"data":{"organizationTypes":[{"value":"custom_rehab","label":"Custom clinic","sublabel":"Configured"}]}}""", WorkFilterOptionsResponse::class.java)
        assertEquals("Configured", options.data!!.organizationTypes!!.single().sublabel)
    }
    @Test fun preservesConfiguredOrderLabelsAndRemovedValidSelection() {
        val options = listOf(WorkOrgOption("all", "All organization types"), WorkOrgOption("custom_rehab", "Rehabilitation partners"), WorkOrgOption("clinic", "Clinics"), WorkOrgOption("clinic", "Duplicate"), WorkOrgOption("other", "Others"), WorkOrgOption("bad!", "Invalid"))
        val result = WorkOrgCatalog.items(options, "custom_old", "Previous category")
        assertEquals(listOf("all", "custom_rehab", "clinic", "other", "custom_old"), result.map { it.value })
        assertEquals("Rehabilitation partners", result[1].label)
        assertEquals("Previous category", result.last().label)
    }
}
