package com.manjugroups.m_connect.ui.lens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A fresh enrollment takes 3 photos (straight, left, right); old side views are never asked for. */
class LensFullSessionPosesTest {

    private fun photo(pose: LensPose) = LensCapturedPhoto(pose, ByteArray(4), 0.8, 480, 600, 200)
    private fun fresh() = LensEnrollUiState(skipped = LensEnrollUiState.optionalSkipped)

    @Test
    fun onlyTheOldSideViewsAreLeftOut() {
        assertEquals(setOf(LensPose.MORE_LEFT, LensPose.MORE_RIGHT), LensEnrollUiState.optionalSkipped)
        val s = fresh()
        assertEquals(LensPose.STRAIGHT, s.target)
        assertEquals(setOf(LensPose.STRAIGHT, LensPose.SLIGHT_LEFT, LensPose.SLIGHT_RIGHT), s.pending)
    }

    @Test
    fun theSessionNeedsStraightLeftAndRight() {
        var s = fresh()
        assertEquals(LensPose.STRAIGHT, s.target)
        s = s.copy(photos = s.photos + (LensPose.STRAIGHT to photo(LensPose.STRAIGHT)))
        assertEquals(LensPose.SLIGHT_LEFT, s.target)
        assertFalse(s.requiredDone)
        s = s.copy(photos = s.photos + (LensPose.SLIGHT_LEFT to photo(LensPose.SLIGHT_LEFT)))
        assertEquals(LensPose.SLIGHT_RIGHT, s.target)
        assertFalse("upload needs all 3 photos", s.requiredDone)
        s = s.copy(photos = s.photos + (LensPose.SLIGHT_RIGHT to photo(LensPose.SLIGHT_RIGHT)))
        assertTrue(s.requiredDone)
        assertTrue(s.allDone)
        assertNull(s.target)
        assertTrue(s.pending.isEmpty())
    }

    @Test
    fun theThirdPhotoOpensTheReview() {
        val vm = LensEnrollViewModel()
        vm.init(0, false, null)
        for (pose in LensPose.guidedOrder) vm.onCaptured(photo(pose))
        assertTrue(vm.state.value.reviewing)
        assertEquals(3, vm.state.value.photos.size)
    }

    @Test
    fun skipDoesNothingBecauseEveryPhotoIsMandatory() {
        val vm = LensEnrollViewModel()
        vm.init(0, false, null)
        vm.skip(LensPose.SLIGHT_LEFT)
        assertTrue(LensPose.SLIGHT_LEFT in vm.state.value.pending)
    }

    @Test
    fun anOldSideViewCanStillBeRetakenOnItsOwn() {
        val vm = LensEnrollViewModel()
        vm.init(5, false, LensPose.MORE_LEFT)
        assertEquals(LensPose.MORE_LEFT, vm.state.value.target)
        assertEquals(setOf(LensPose.MORE_LEFT), vm.state.value.pending)
    }
}
