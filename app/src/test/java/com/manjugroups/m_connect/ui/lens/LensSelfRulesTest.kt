package com.manjugroups.m_connect.ui.lens

import com.manjugroups.m_connect.network.LensCaptureItem
import com.manjugroups.m_connect.network.LensReenrollGrant
import com.manjugroups.m_connect.network.LensReenrollRequestInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lens self-enrollment / re-enroll rules (docs/lens-self-enrollment-web-api.md). */
class LensSelfRulesTest {

    private val photos = listOf(
        LensCaptureItem(captureId = "c1", pose = "straight"),
        LensCaptureItem(captureId = "c2", pose = "slight_left"),
        LensCaptureItem(captureId = "c3", pose = "slight_right"),
    )

    @Test
    fun onlySuperAdminOrReenrollPermissionManages() {
        assertTrue(LensSelfRules.isManager("super-admin", emptySet()))
        assertTrue(LensSelfRules.isManager(" Super-Admin ", emptySet()))
        assertTrue(LensSelfRules.isManager("staff", setOf("lens.reenroll")))
        // The old enroll permission alone no longer shows other staff.
        assertFalse(LensSelfRules.isManager("hr", setOf("lens.enroll")))
        assertFalse(LensSelfRules.isManager("admin", emptySet()))
        assertFalse(LensSelfRules.isManager(null, emptySet()))
    }

    @Test
    fun nonManagersOpenOnlyThemselves() {
        assertTrue(LensSelfRules.canOpenStaff("staff", emptySet(), "me", "me"))
        assertFalse(LensSelfRules.canOpenStaff("staff", emptySet(), "me", "other"))
        assertFalse(LensSelfRules.canOpenStaff("staff", emptySet(), null, "me"))
        assertFalse(LensSelfRules.canOpenStaff("staff", emptySet(), "me", ""))
        assertTrue(LensSelfRules.canOpenStaff("super-admin", emptySet(), "me", "other"))
        assertTrue(LensSelfRules.canOpenStaff("x", setOf("lens.reenroll"), "me", "other"))
    }

    @Test
    fun taskParsing() {
        assertEquals(LensSelfRules.Task.ENROLL, LensSelfRules.task("enroll"))
        assertEquals(LensSelfRules.Task.REENROLL, LensSelfRules.task(" REENROLL "))
        assertNull(LensSelfRules.task(null))
        assertNull(LensSelfRules.task("something_new"))
    }

    @Test
    fun firstEnrollmentOffersOnlyTheFullHeadTurn() {
        val a = LensSelfRules.selfActions(LensSelfRules.Task.ENROLL, null, null, emptyList())
        assertTrue(a.enrollFirstTime)
        assertFalse(a.reenrollAll)
        assertTrue(a.retakePoses.isEmpty())
        assertFalse(a.canRequest) // nothing to re-enroll yet
    }

    @Test
    fun enrolledWithoutGrantCanOnlyRequest() {
        val a = LensSelfRules.selfActions(null, null, null, photos)
        assertFalse(a.enrollFirstTime)
        assertFalse(a.reenrollAll)
        assertTrue(a.retakePoses.isEmpty())
        assertTrue(a.canRequest)
        assertFalse(a.canCancelRequest)
    }

    @Test
    fun pendingRequestBlocksAnotherAndCanBeCancelled() {
        val req = LensReenrollRequestInfo(requestId = "r1", status = "pending", all = true)
        val a = LensSelfRules.selfActions(null, null, req, photos)
        assertFalse(a.canRequest)
        assertTrue(a.canCancelRequest)
        // A rejected request does not block a new one.
        val rejected = LensSelfRules.selfActions(null, null, req.copy(status = "rejected"), photos)
        assertTrue(rejected.canRequest)
        assertFalse(rejected.canCancelRequest)
    }

    @Test
    fun allGrantMeansFullReenrollWithReplace() {
        val grant = LensReenrollGrant(grantId = "g", all = true)
        val a = LensSelfRules.selfActions(LensSelfRules.Task.REENROLL, grant, null, photos)
        assertTrue(a.reenrollAll)
        assertFalse(a.enrollFirstTime)
        assertTrue(a.retakePoses.isEmpty())
        assertFalse(a.canRequest)
        assertEquals("all photos = the 3 photos the app takes", LensPose.guidedOrder.toSet(), LensSelfRules.grantedPoses(grant))
    }

    @Test
    fun selectedGrantRetakesExactlyThosePoses() {
        val grant = LensReenrollGrant(grantId = "g", all = false, poses = listOf("slight_left", "more_right", "bogus"))
        val a = LensSelfRules.selfActions(LensSelfRules.Task.REENROLL, grant, null, photos)
        assertFalse(a.reenrollAll)
        assertEquals("old more_* side views are never retaken", setOf(LensPose.SLIGHT_LEFT), a.retakePoses)
        assertFalse(a.canRequest)
        // A grant outranks a stale "enroll" task: never a second first-enrollment.
        assertFalse(LensSelfRules.selfActions(LensSelfRules.Task.ENROLL, grant, null, photos).enrollFirstTime)
    }

    @Test
    fun requestValidation() {
        assertNotNull(LensSelfRules.validateRequest(all = false, poses = emptyList(), reason = null))
        assertNull(LensSelfRules.validateRequest(all = true, poses = emptyList(), reason = null))
        assertNull(LensSelfRules.validateRequest(all = false, poses = listOf(LensPose.STRAIGHT), reason = "  blurry "))
        assertNotNull(LensSelfRules.validateRequest(all = true, poses = emptyList(), reason = "x".repeat(301)))
        assertNull(LensSelfRules.cleanReason("   "))
        assertEquals("blurry", LensSelfRules.cleanReason("  blurry "))
    }

    @Test
    fun requestHighlightsTheRightPhotos() {
        assertEquals(LensPose.entries.toSet(), LensSelfRules.highlightedPoses(true, listOf("straight")))
        assertEquals(
            setOf(LensPose.STRAIGHT, LensPose.MORE_LEFT),
            LensSelfRules.highlightedPoses(false, listOf("straight", "more_left", "bogus")),
        )
        assertTrue(LensSelfRules.highlightedPoses(false, emptyList()).isEmpty())
        assertTrue(LensSelfRules.highlightedPoses(null, null).isEmpty())
    }

    @Test
    fun scopeAndHomeCard() {
        assertEquals("All photos", LensSelfRules.scopeLabel(true, listOf("straight")))
        assertEquals("Straight, Left", LensSelfRules.scopeLabel(false, listOf("straight", "slight_left")))
        assertNull(LensSelfRules.taskCard(null, null))
        assertEquals("Enroll your face for Lens", LensSelfRules.taskCard(LensSelfRules.Task.ENROLL, null)?.title)
        val card = LensSelfRules.taskCard(LensSelfRules.Task.REENROLL, LensReenrollGrant(all = false, poses = listOf("more_left")))
        assertEquals("Re-enroll your face photos", card?.title)
        assertTrue(card!!.body.contains("More left"))
    }

    @Test
    fun aGrantForOnlyOldSideViewsLeavesNothingToTake() {
        val grant = LensReenrollGrant(grantId = "g", all = false, poses = listOf("more_left", "more_right"))
        assertTrue(LensSelfRules.grantedPoses(grant).isEmpty())
        val a = LensSelfRules.selfActions(LensSelfRules.Task.REENROLL, grant, null, photos)
        assertTrue(a.retakePoses.isEmpty())
        assertFalse(a.reenrollAll)
    }
}
