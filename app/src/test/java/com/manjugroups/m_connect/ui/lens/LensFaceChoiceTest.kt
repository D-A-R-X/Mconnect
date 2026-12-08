package com.manjugroups.m_connect.ui.lens

import com.manjugroups.m_connect.ui.lens.LensFaceChoice.FaceBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The person enrolling is the largest face; far-away faces are ignored and painted over. */
class LensFaceChoiceTest {

    private val me = FaceBox(left = 300, top = 400, width = 400, height = 500)

    @Test
    fun noFaceMeansNoChoice() {
        assertNull(LensFaceChoice.choose(emptyList()))
    }

    @Test
    fun aloneIsJustTheMainFace() {
        val c = LensFaceChoice.choose(listOf(me))!!
        assertEquals(0, c.main)
        assertEquals(0, c.blocking)
        assertTrue(c.ignored.isEmpty())
        assertEquals(1, c.effectiveCount)
    }

    @Test
    fun aPersonFarBehindIsIgnored() {
        val far = FaceBox(left = 900, top = 300, width = 90, height = 110) // ~22% of my width
        val c = LensFaceChoice.choose(listOf(far, me))!!
        assertEquals(1, c.main) // index of me
        assertEquals(0, c.blocking) // does not block the capture
        assertEquals(listOf(0), c.ignored)
        assertEquals(1, c.effectiveCount)
    }

    @Test
    fun aPersonBesideMeStillBlocks() {
        val near = FaceBox(left = 800, top = 420, width = 330, height = 420) // 82% of my width
        val c = LensFaceChoice.choose(listOf(me, near))!!
        assertEquals(0, c.main)
        assertEquals(1, c.blocking)
        assertTrue(c.ignored.isEmpty())
        assertEquals(2, c.effectiveCount)
    }

    @Test
    fun theThresholdIsHalfTheWidth() {
        val justFar = FaceBox(900, 300, 199, 250) // just under 50% of 400
        val justNear = FaceBox(900, 300, 200, 250) // exactly 50%
        assertEquals(0, LensFaceChoice.choose(listOf(me, justFar))!!.blocking)
        assertEquals(1, LensFaceChoice.choose(listOf(me, justNear))!!.blocking)
    }

    @Test
    fun mixedFarAndNear() {
        val far = FaceBox(1000, 200, 80, 100)
        val near = FaceBox(800, 420, 300, 380)
        val c = LensFaceChoice.choose(listOf(far, me, near))!!
        assertEquals(1, c.main)
        assertEquals(1, c.blocking)
        assertEquals(listOf(0), c.ignored)
        assertEquals(2, c.effectiveCount)
    }

    @Test
    fun maskCoversTheIgnoredFaceInsideTheCrop() {
        val crop = LensFaceCrop.Box(left = 200, top = 300, width = 700, height = 800)
        val far = FaceBox(left = 760, top = 420, width = 80, height = 100)
        val masks = LensFaceChoice.maskRects(listOf(far), crop)
        assertEquals(1, masks.size)
        val m = masks.first()
        // Grown by 25% (20 x 25 px), in crop coordinates, and inside the crop.
        assertEquals(760 - 20 - 200, m.left)
        assertEquals(420 - 25 - 300, m.top)
        assertEquals(80 + 40, m.width)
        assertEquals(100 + 50, m.height)
        assertTrue(m.right <= crop.width && m.bottom <= crop.height)
    }

    @Test
    fun maskIsClippedAtTheCropEdge() {
        val crop = LensFaceCrop.Box(left = 200, top = 300, width = 700, height = 800)
        // Half in, half out on the right edge.
        val edge = FaceBox(left = 860, top = 500, width = 100, height = 120)
        val m = LensFaceChoice.maskRects(listOf(edge), crop).single()
        assertEquals(crop.width, m.right)
    }

    @Test
    fun faceOutsideTheCropNeedsNoMask() {
        val crop = LensFaceCrop.Box(left = 200, top = 300, width = 700, height = 800)
        val outside = FaceBox(left = 1500, top = 500, width = 90, height = 110)
        assertTrue(LensFaceChoice.maskRects(listOf(outside), crop).isEmpty())
    }
}
