package com.manjugroups.m_connect.ui.lens

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.network.LensCaptureItem
import com.manjugroups.m_connect.ui.common.Floater
import com.manjugroups.m_connect.ui.common.MconnectButtons

/**
 * "Request re-enroll": All photos, or tick the photos to redo, plus an optional
 * reason. Validation is [LensSelfRules.validateRequest]; the server enforces it too.
 */
object LensReenrollRequestSheet {

    fun show(
        ctx: Context,
        captures: List<LensCaptureItem>,
        onSend: (all: Boolean, poses: List<LensPose>, reason: String?) -> Unit,
    ) {
        val dialog = BottomSheetDialog(ctx)
        val pad = dp(ctx, 20)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(attr(ctx, R.attr.colorSurfacePrimary))
                val r = dp(ctx, 22).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(pad, dp(ctx, 10), pad, pad)
        }
        root.addView(View(ctx).apply {
            background = GradientDrawable().apply {
                setColor(attr(ctx, R.attr.colorBorder))
                cornerRadius = dp(ctx, 3).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 36), dp(ctx, 4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(ctx, 12)
            }
        })
        root.addView(text(ctx, ctx.getString(R.string.lens_request_title), 17f, R.font.inter_bold, R.attr.colorForegroundPrimary))

        val group = RadioGroup(ctx).apply { orientation = RadioGroup.VERTICAL }
        val allBtn = RadioButton(ctx).apply {
            id = View.generateViewId()
            text = ctx.getString(R.string.lens_request_all)
            isChecked = true
        }
        val someBtn = RadioButton(ctx).apply {
            id = View.generateViewId()
            text = ctx.getString(R.string.lens_request_some)
        }
        group.addView(allBtn)
        group.addView(someBtn)
        root.addView(group, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(ctx, 6) })

        // The photos the person has (any pose without a photo can't be "redone").
        val havePoses = LensPose.guidedOrder.filter { pose -> captures.any { it.pose == pose.key } }
        val boxes = havePoses.map { pose ->
            CheckBox(ctx).apply {
                text = pose.label
                isEnabled = false
            }
        }
        val boxList = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 28), 0, 0, 0)
            boxes.forEach(::addView)
        }
        root.addView(boxList)
        group.setOnCheckedChangeListener { _, checkedId ->
            val some = checkedId == someBtn.id
            boxes.forEach { it.isEnabled = some }
        }

        val reason = EditText(ctx).apply {
            hint = ctx.getString(R.string.lens_request_reason_hint)
            textSize = 15f
            filters = arrayOf(InputFilter.LengthFilter(LensSelfRules.REASON_MAX))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setTextColor(attr(ctx, R.attr.colorForegroundPrimary))
            setHintTextColor(attr(ctx, R.attr.colorForegroundMuted))
            background = GradientDrawable().apply {
                setColor(attr(ctx, R.attr.colorSurfaceSecondary))
                cornerRadius = dp(ctx, 12).toFloat()
                setStroke(dp(ctx, 1), attr(ctx, R.attr.colorBorder))
            }
            setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
            minLines = 2
        }
        root.addView(reason, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(ctx, 10); bottomMargin = dp(ctx, 14) })

        root.addView(MconnectButtons.create(ctx, MconnectButtons.Kind.PRIMARY, ctx.getString(R.string.lens_request_send)) {
            val all = allBtn.isChecked
            val poses = havePoses.filterIndexed { i, _ -> boxes[i].isChecked }
            val problem = LensSelfRules.validateRequest(all, poses, reason.text?.toString())
            if (problem != null) {
                Floater.warning(problem)
                return@create
            }
            dialog.dismiss()
            onSend(all, poses, reason.text?.toString())
        }, fullWidth(ctx))
        root.addView(MconnectButtons.create(ctx, MconnectButtons.Kind.SECONDARY, ctx.getString(R.string.lens_select_cancel)) {
            dialog.dismiss()
        }, fullWidth(ctx).apply { topMargin = dp(ctx, 8) })

        dialog.setContentView(root)
        (root.parent as? View)?.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        dialog.show()
    }

    private fun fullWidth(ctx: Context) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
    )

    private fun text(ctx: Context, value: String, sp: Float, font: Int, colorAttr: Int) = TextView(ctx).apply {
        text = value
        textSize = sp
        setTextColor(attr(ctx, colorAttr))
        runCatching { ResourcesCompat.getFont(ctx, font) }.getOrNull()?.let { typeface = it }
    }

    private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    private fun attr(ctx: Context, attr: Int): Int {
        val tv = TypedValue()
        ctx.theme.resolveAttribute(attr, tv, true)
        return tv.data
    }
}
