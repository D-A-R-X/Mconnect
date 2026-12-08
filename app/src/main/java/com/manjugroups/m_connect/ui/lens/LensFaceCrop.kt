package com.manjugroups.m_connect.ui.lens

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Face crop for the photo sent to Lens: the face and its sides (ears, hair)
 * only, never the neck, chest or shirt (19 Nov 2026: 1.9x/2.3x still showed
 * the chest). Pure math (no Android) so it is unit-tested.
 *
 * Lens rule: never cut the chin or forehead. The box is the face box grown to
 * about 1.45x its width and 1.6x its height, moved up 8% of the face height
 * (hair and forehead), made 4:5 portrait by growing the short side, then
 * kept inside the frame (it slides; it only shrinks when the frame itself is
 * smaller, and never below the face plus a small margin).
 */
object LensFaceCrop {

    data class Box(val left: Int, val top: Int, val width: Int, val height: Int) {
        val right: Int get() = left + width
        val bottom: Int get() = top + height
    }

    const val WIDTH_FACTOR = 1.45f
    const val HEIGHT_FACTOR = 1.6f
    /**
     * Side views: ML Kit's box around a turned head hugs the visible face and
     * clips the ear and the back of the head, which the Lens detector needs to
     * recognise a profile as the same person. A little more room on each side.
     */
    const val SIDE_WIDTH_FACTOR = 1.8f
    const val SIDE_HEIGHT_FACTOR = 1.7f
    /** |yaw| from which a photo counts as a side view for the crop. */
    const val SIDE_YAW = 28f
    const val SHIFT_UP = 0.08f
    /** Portrait width / height. */
    const val ASPECT = 0.8f
    /** Smallest box when the frame is tight: face plus this margin on each side. */
    private const val MIN_MARGIN = 0.08f
    /** Crops narrower than this are upscaled to [UPSCALE_TO] px wide. */
    const val UPSCALE_BELOW = 360
    const val UPSCALE_TO = 480

    fun cropBox(
        faceLeft: Float, faceTop: Float, faceWidth: Float, faceHeight: Float,
        imageWidth: Int, imageHeight: Int,
        widthFactor: Float = WIDTH_FACTOR,
        heightFactor: Float = HEIGHT_FACTOR,
    ): Box {
        if (imageWidth <= 0 || imageHeight <= 0) return Box(0, 0, max(0, imageWidth), max(0, imageHeight))
        if (faceWidth <= 0f || faceHeight <= 0f) return Box(0, 0, imageWidth, imageHeight)
        val cx = faceLeft + faceWidth / 2f
        val cy = faceTop + faceHeight / 2f - SHIFT_UP * faceHeight

        var w = faceWidth * widthFactor
        var h = faceHeight * heightFactor
        // 4:5 portrait by growing the short side (never cuts the head).
        if (w / h < ASPECT) w = h * ASPECT else h = w / ASPECT

        // Frame smaller than the box: shrink to the frame, then back toward
        // 4:5 by trimming the long side, but never below face + margin.
        val minW = faceWidth * (1f + 2 * MIN_MARGIN)
        val minH = faceHeight * (1f + 2 * MIN_MARGIN)
        w = min(w, imageWidth.toFloat())
        h = min(h, imageHeight.toFloat())
        if (w / h > ASPECT) w = max(h * ASPECT, min(w, minW)) else h = max(w / ASPECT, min(h, minH))
        w = min(w, imageWidth.toFloat())
        h = min(h, imageHeight.toFloat())

        val width = w.roundToInt().coerceIn(1, imageWidth)
        val height = h.roundToInt().coerceIn(1, imageHeight)
        val left = (cx - width / 2f).roundToInt().coerceIn(0, imageWidth - width)
        val top = (cy - height / 2f).roundToInt().coerceIn(0, imageHeight - height)
        return Box(left, top, width, height)
    }

    /** Output size: native pixels, or upscaled to [UPSCALE_TO] wide when the crop is tiny. */
    fun outputSize(cropWidth: Int, cropHeight: Int): Pair<Int, Int> {
        if (cropWidth <= 0 || cropHeight <= 0) return cropWidth to cropHeight
        if (cropWidth >= UPSCALE_BELOW) return cropWidth to cropHeight
        val scale = UPSCALE_TO.toFloat() / cropWidth
        return UPSCALE_TO to (cropHeight * scale).roundToInt()
    }
}
