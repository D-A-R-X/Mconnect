package com.manjugroups.m_connect.ui.common

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.SingleLineTransformationMethod
import android.text.style.ReplacementSpan
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.manjugroups.m_connect.R
import java.lang.ref.WeakReference
import kotlin.math.PI
import kotlin.math.cos

/**
 * The one button loading state for the whole app: a small spinner next to an
 * in-progress label ("Signing in", "Saving"), in the button's own text colour,
 * centred together on the button.
 *
 *   ButtonLoader.start(binding.btnSubmit, "Saving")
 *   ...
 *   ButtonLoader.stop(binding.btnSubmit)
 *
 * Works on a MaterialButton / Button / TextView, and on a custom button
 * container (FrameLayout or LinearLayout) whose label is its first TextView.
 * While loading, the button keeps its colour and width and ignores taps;
 * stop() puts back exactly what it showed before (text, icon, width,
 * clickability). Calling start() twice or stop() without start() is safe.
 */
object ButtonLoader {

    private class State(
        val label: TextView,
        val text: CharSequence?,
        val startDrawable: Drawable?,
        val padding: Int,
        val minWidth: Int,
        val clickable: Boolean,
        val enabled: Boolean,
        val materialIcon: Drawable?,
        val materialIconGravity: Int,
        val materialIconPadding: Int,
        val spinner: SpinnerDrawable,
        /** The spinner sits inside the text, right before the label. */
        val inline: Boolean,
        val gap: Int,
    )

    fun isLoading(button: View): Boolean = button.getTag(R.id.button_loader_state) is State

    fun start(button: View, label: CharSequence) {
        (button.getTag(R.id.button_loader_state) as? State)?.let { state ->
            state.label.text =
                if (state.inline) withInlineSpinner(state.spinner, label, state.gap) else label
            return
        }
        val textView = labelOf(button) ?: return
        val material = textView as? MaterialButton
        val inline = material == null && keepsSpans(textView)
        val spinner = SpinnerDrawable(
            host = textView,
            color = textView.currentTextColor,
            // Inline it must fit the text line, so a wrap_content button
            // doesn't change height while loading.
            sizePx = if (inline) inlineSpinnerSize(textView) else dp(textView, 18),
            strokePx = dp(textView, 2).toFloat(),
        )
        val gap = dp(button, 8)
        val state = State(
            label = textView,
            text = textView.text,
            startDrawable = textView.compoundDrawablesRelative[0],
            padding = textView.compoundDrawablePadding,
            minWidth = button.minimumWidth,
            clickable = button.isClickable,
            enabled = button.isEnabled,
            materialIcon = material?.icon,
            materialIconGravity = material?.iconGravity ?: 0,
            materialIconPadding = material?.iconPadding ?: 0,
            spinner = spinner,
            inline = inline,
            gap = gap,
        )
        button.setTag(R.id.button_loader_state, state)

        // Keep the width so the button doesn't jump when the label changes.
        if (button.width > 0) button.minimumWidth = button.width
        spinner.setBounds(0, 0, spinner.intrinsicWidth, spinner.intrinsicHeight)
        if (material != null) {
            material.icon = spinner
            material.iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            material.iconPadding = gap
            material.iconTint = null
            textView.text = label
        } else if (inline) {
            // A compound drawable sits at the view's edge, so on a wide
            // centred button (match_parent TextView) the spinner was far
            // left of the text. Inside the text it stays next to the label,
            // and the two are centred together.
            textView.text = withInlineSpinner(spinner, label, gap)
        } else {
            val d = textView.compoundDrawablesRelative
            textView.setCompoundDrawablesRelative(spinner, d[1], d[2], d[3])
            textView.compoundDrawablePadding = gap
            textView.text = label
        }
        spinner.start()
        // Taps are ignored without greying the button out (a disabled
        // MaterialButton loses its colour).
        button.isClickable = false
        button.isEnabled = true
        button.contentDescription = label
    }

    fun stop(button: View) {
        val state = button.getTag(R.id.button_loader_state) as? State ?: return
        button.setTag(R.id.button_loader_state, null)
        state.spinner.stop()
        val textView = state.label
        val material = textView as? MaterialButton
        if (material != null) {
            material.icon = state.materialIcon
            material.iconGravity = state.materialIconGravity
            material.iconPadding = state.materialIconPadding
        } else if (!state.inline) {
            val d = textView.compoundDrawablesRelative
            textView.setCompoundDrawablesRelative(state.startDrawable, d[1], d[2], d[3])
            textView.compoundDrawablePadding = state.padding
        }
        textView.text = state.text
        button.minimumWidth = state.minWidth
        button.isClickable = state.clickable
        button.isEnabled = state.enabled
        button.contentDescription = null
    }

    /** start(label) when [loading], else stop(). */
    fun set(button: View, loading: Boolean, label: CharSequence) {
        if (loading) start(button, label) else stop(button)
    }

    private fun labelOf(button: View): TextView? = when (button) {
        is TextView -> button
        is ViewGroup -> firstTextView(button)
        else -> null
    }

    private fun firstTextView(group: ViewGroup): TextView? {
        for (i in 0 until group.childCount) {
            when (val child = group.getChildAt(i)) {
                is TextView -> if (child.visibility == View.VISIBLE) return child
                is ViewGroup -> firstTextView(child)?.let { return it }
            }
        }
        return null
    }

    private fun dp(view: View, value: Int): Int =
        (value * view.resources.displayMetrics.density).toInt()

    /**
     * Spans survive only with no text transformation or the single-line one;
     * all-caps drops them on older Android, so those keep the edge drawable.
     */
    private fun keepsSpans(textView: TextView): Boolean {
        val method = textView.transformationMethod
        return method == null || method is SingleLineTransformationMethod
    }

    private fun inlineSpinnerSize(textView: TextView): Int {
        val metrics = textView.paint.fontMetricsInt
        val lineHeight = metrics.descent - metrics.ascent
        return lineHeight.coerceIn(dp(textView, 12), dp(textView, 18))
    }

    private fun withInlineSpinner(spinner: Drawable, label: CharSequence, gap: Int): CharSequence =
        SpannableStringBuilder("\uFFFC").apply {
            setSpan(InlineDrawableSpan(spinner, gap), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append(label)
        }

    /** Draws [drawable] centred on the text line, followed by [gapPx]. */
    private class InlineDrawableSpan(
        private val drawable: Drawable,
        private val gapPx: Int,
    ) : ReplacementSpan() {
        override fun getSize(
            paint: Paint,
            text: CharSequence?,
            start: Int,
            end: Int,
            fm: Paint.FontMetricsInt?,
        ): Int {
            // Keep the line height of the text itself.
            if (fm != null) paint.getFontMetricsInt(fm)
            return drawable.bounds.width() + gapPx
        }

        override fun draw(
            canvas: Canvas,
            text: CharSequence?,
            start: Int,
            end: Int,
            x: Float,
            top: Int,
            y: Int,
            bottom: Int,
            paint: Paint,
        ) {
            val metrics = paint.fontMetricsInt
            val centerY = y + (metrics.ascent + metrics.descent) / 2f
            canvas.save()
            canvas.translate(x, centerY - drawable.bounds.height() / 2f)
            drawable.draw(canvas)
            canvas.restore()
        }
    }

    /**
     * A rotating arc that grows and shrinks. Self-contained: it drives its own
     * frames and invalidates the host view directly, so it animates the same
     * whether it sits in a MaterialButton icon slot or a compound drawable.
     * (Material's IndeterminateDrawable stayed frozen as a dot as a button icon.)
     */
    private class SpinnerDrawable(
        host: View,
        color: Int,
        private val sizePx: Int,
        strokePx: Float,
    ) : Drawable(), Animatable {

        private val host = WeakReference(host)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            strokeCap = Paint.Cap.ROUND
            this.color = color
        }
        private val oval = RectF()
        private var startedAt = SystemClock.uptimeMillis()
        private val ticker = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1_000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                invalidateSelf()
                this@SpinnerDrawable.host.get()?.invalidate()
            }
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val inset = paint.strokeWidth / 2f
            oval.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
            val t = (SystemClock.uptimeMillis() - startedAt).toFloat()
            // One full turn every 0.9 s; the arc breathes between 40° and 270°
            // every 1.4 s so the motion reads as "working", not a static ring.
            val rotation = (t / 900f * 360f) % 360f
            val phase = (t % 1_400f) / 1_400f
            val sweep = 40f + 230f * (0.5f - 0.5f * cos(2.0 * PI * phase).toFloat())
            canvas.drawArc(oval, rotation - 90f, sweep, false, paint)
        }

        override fun start() {
            if (ticker.isRunning) return
            startedAt = SystemClock.uptimeMillis()
            ticker.start()
        }

        override fun stop() = ticker.cancel()
        override fun isRunning(): Boolean = ticker.isRunning
        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
