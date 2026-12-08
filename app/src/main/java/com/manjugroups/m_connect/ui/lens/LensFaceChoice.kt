package com.manjugroups.m_connect.ui.lens

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Which face in the frame is the person enrolling, and what to do about the
 * others. Pure (no Android types), so it is unit-tested.
 *
 * Before: any second face, however small and far behind, stopped the capture
 * ("Only one person in the frame"), and a person behind could still end up in
 * the cropped photo and make Lens refuse it.
 *
 * Now: the person enrolling is the largest face. Another face much smaller than
 * theirs (under [FAR_RATIO] of their width) is far away and ignored. A face of
 * a similar size (someone standing next to them) still blocks the capture. Any
 * ignored face that falls inside the photo's crop is painted over with a flat
 * gray, so Lens only ever sees one face.
 */
object LensFaceChoice {

    /** Another face narrower than this share of the main face's width is "far away". */
    const val FAR_RATIO = 0.5f

    /** How much bigger than the face box the painted-over area is. */
    const val MASK_GROW = 0.25f

    data class FaceBox(val left: Int, val top: Int, val width: Int, val height: Int) {
        val area: Long get() = width.toLong() * height
    }

    /**
     * @property main index of the largest face.
     * @property blocking how many OTHER faces are close enough in size to block the capture.
     * @property ignored indexes of the far-away faces (to paint over).
     */
    data class Choice(val main: Int, val blocking: Int, val ignored: List<Int>) {
        /** Faces the capture rules see: the main one plus any blocking one. */
        val effectiveCount: Int get() = 1 + blocking
    }

    fun choose(boxes: List<FaceBox>): Choice? {
        if (boxes.isEmpty()) return null
        val main = boxes.indices.maxByOrNull { boxes[it].area } ?: return null
        val mainWidth = boxes[main].width
        var blocking = 0
        val ignored = mutableListOf<Int>()
        boxes.forEachIndexed { index, box ->
            if (index == main) return@forEachIndexed
            if (box.width >= FAR_RATIO * mainWidth) blocking++ else ignored += index
        }
        return Choice(main, blocking, ignored)
    }

    /**
     * Areas to paint over, in the CROP's own coordinates: each ignored face grown
     * by [MASK_GROW], clipped to the crop, skipping any that miss the crop.
     */
    fun maskRects(ignored: List<FaceBox>, crop: LensFaceCrop.Box): List<LensFaceCrop.Box> =
        ignored.mapNotNull { f ->
            val growW = (f.width * MASK_GROW).roundToInt()
            val growH = (f.height * MASK_GROW).roundToInt()
            val left = max(f.left - growW, crop.left)
            val top = max(f.top - growH, crop.top)
            val right = min(f.left + f.width + growW, crop.right)
            val bottom = min(f.top + f.height + growH, crop.bottom)
            if (right <= left || bottom <= top) null
            else LensFaceCrop.Box(left - crop.left, top - crop.top, right - left, bottom - top)
        }
}
