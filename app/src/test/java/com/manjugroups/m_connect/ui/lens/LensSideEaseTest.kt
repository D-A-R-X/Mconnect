package com.manjugroups.m_connect.ui.lens

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** A refused side view makes the next try ask for a smaller turn. */
class LensSideEaseTest {

    @Before @After
    fun reset() = LensCapturePolicy.resetSideEase()

    @Test
    fun refusedSideViewMovesTheWindowTowardTheCamera() {
        assertEquals(24f, LensCapturePolicy.moreMin(), 0f)
        assertEquals(34f, LensCapturePolicy.moreMax(), 0f)
        LensCapturePolicy.noteSideRefused(listOf(LensPose.MORE_LEFT))
        assertEquals(16f, LensCapturePolicy.moreMin(), 0f)
        assertEquals(26f, LensCapturePolicy.moreMax(), 0f)
        LensCapturePolicy.noteSideRefused(listOf(LensPose.MORE_RIGHT))
        assertEquals("never eased past one step", 8f, LensCapturePolicy.sideEase, 0f)
    }

    @Test
    fun otherRefusalsDoNotEase() {
        LensCapturePolicy.noteSideRefused(listOf(LensPose.STRAIGHT, LensPose.SLIGHT_LEFT))
        assertEquals(0f, LensCapturePolicy.sideEase, 0f)
    }

    @Test
    fun askedSideViewWinsOverTheSlightWindowItOverlaps() {
        assertEquals(LensPose.SLIGHT_LEFT, LensCapturePolicy.poseFor(20f))
        LensCapturePolicy.noteSideRefused(listOf(LensPose.MORE_LEFT))
        assertEquals(LensPose.MORE_LEFT, LensCapturePolicy.poseFor(20f, LensPose.MORE_LEFT))
        assertEquals("wrong side is never the asked pose", LensPose.SLIGHT_RIGHT, LensCapturePolicy.poseFor(-20f, LensPose.MORE_LEFT))
    }
}
