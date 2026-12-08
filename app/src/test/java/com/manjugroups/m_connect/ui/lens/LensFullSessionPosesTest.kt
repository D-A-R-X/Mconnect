package com.manjugroups.m_connect.ui.lens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A fresh full head turn asks for all five angles: none is optional. */
class LensFullSessionPosesTest {

    private fun photo(pose: LensPose) = LensCapturedPhoto(pose, ByteArray(4), 0.8, 480, 600, 200)
    private fun fresh() = LensEnrollUiState(skipped = LensEnrollUiState.optionalSkipped)

    @Test
    fun noPoseIsSkippedByDefault() {
        assertTrue(LensEnrollUiState.optionalSkipped.isEmpty())
        val s = fresh()
        assertEquals(LensPose.STRAIGHT, s.target)
        assertEquals(LensPose.entries.toSet(), s.pending)
    }

    @Test
    fun theSessionNeedsAllFivePhotos() {
        var s = fresh()
        for (pose in listOf(LensPose.STRAIGHT, LensPose.SLIGHT_LEFT, LensPose.MORE_LEFT, LensPose.SLIGHT_RIGHT)) {
            s = s.copy(photos = s.photos + (pose to photo(pose)))
            assertFalse(s.allDone)
            assertFalse("upload needs every angle", s.requiredDone)
        }
        assertEquals(LensPose.MORE_RIGHT, s.target)
        s = s.copy(photos = s.photos + (LensPose.MORE_RIGHT to photo(LensPose.MORE_RIGHT)))
        assertTrue(s.requiredDone)
        assertTrue(s.allDone)
        assertNull(s.target)
        assertTrue(s.pending.isEmpty())
    }

    @Test
    fun skipDoesNothingBecauseEveryPoseIsMandatory() {
        val vm = LensEnrollViewModel()
        vm.init(0, false, null)
        vm.skip(LensPose.MORE_LEFT)
        assertTrue(LensPose.MORE_LEFT in vm.state.value.pending)
    }
}
