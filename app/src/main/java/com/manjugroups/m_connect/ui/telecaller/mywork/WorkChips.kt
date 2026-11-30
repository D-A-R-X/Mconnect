package com.manjugroups.m_connect.ui.telecaller.mywork

import android.content.Context
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.TextView
import androidx.annotation.AttrRes
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.telecaller.mywork.MyWorkFormat

/** Small status pills for the telecalling screens, coloured by tone with theme attrs. */
object WorkChips {

    fun background(tone: MyWorkFormat.Tone): Int = when (tone) {
        MyWorkFormat.Tone.INFO -> R.drawable.bg_badge_info
        MyWorkFormat.Tone.SUCCESS -> R.drawable.bg_badge_success
        MyWorkFormat.Tone.WARNING -> R.drawable.bg_badge_warning
        MyWorkFormat.Tone.ERROR -> R.drawable.bg_badge_error
        MyWorkFormat.Tone.NEUTRAL -> R.drawable.bg_badge_neutral
    }

    @AttrRes
    fun textAttr(tone: MyWorkFormat.Tone): Int = when (tone) {
        MyWorkFormat.Tone.INFO -> R.attr.colorInfo
        MyWorkFormat.Tone.SUCCESS -> R.attr.colorSuccess
        MyWorkFormat.Tone.WARNING -> R.attr.colorWarning
        MyWorkFormat.Tone.ERROR -> R.attr.colorError
        MyWorkFormat.Tone.NEUTRAL -> R.attr.colorForegroundSecondary
    }

    fun color(ctx: Context, @AttrRes attr: Int): Int {
        val tv = TypedValue()
        ctx.theme.resolveAttribute(attr, tv, true)
        return tv.data
    }

    fun style(view: TextView, chip: MyWorkFormat.Chip) {
        view.text = chip.text
        view.setBackgroundResource(background(chip.tone))
        view.setTextColor(color(view.context, textAttr(chip.tone)))
    }

    fun make(ctx: Context, chip: MyWorkFormat.Chip): TextView = TextView(ctx).apply {
        val h = ctx.resources.getDimensionPixelSize(R.dimen.work_chip_height)
        layoutParams = ViewGroup.MarginLayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, h)
        minHeight = h
        gravity = android.view.Gravity.CENTER
        includeFontPadding = false
        maxLines = 1
        setPadding(dp(ctx, 8), 0, dp(ctx, 8), 0)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = androidx.core.content.res.ResourcesCompat.getFont(ctx, R.font.inter_semibold)
        style(this, chip)
    }

    fun fill(group: ViewGroup, chips: List<MyWorkFormat.Chip>) {
        group.removeAllViews()
        chips.forEach { group.addView(make(group.context, it)) }
        group.visibility = if (chips.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
    }

    private fun dp(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density).toInt()
}
