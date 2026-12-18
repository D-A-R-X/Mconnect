package com.manjugroups.m_connect.ui.telecaller.mywork

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.databinding.ItemMyWorkBannerBinding
import com.manjugroups.m_connect.databinding.ItemMyWorkBinding
import com.manjugroups.m_connect.databinding.ItemMyWorkNotConnectedBinding
import com.manjugroups.m_connect.databinding.ItemMyWorkProgressBinding
import com.manjugroups.m_connect.databinding.ItemMyWorkSectionHeaderBinding
import com.manjugroups.m_connect.telecaller.mywork.MissionItem
import com.manjugroups.m_connect.telecaller.mywork.MissionPage
import com.manjugroups.m_connect.telecaller.mywork.MyWorkFormat

sealed class WorkRow(val key: String) {
    data class Progress(
        val counts: MissionPage,
        val title: String,
        val day: com.manjugroups.m_connect.telecaller.dashboard.DayStats? = null,
    ) : WorkRow("progress")
    data class Banner(val id: String, val title: String, val subtitle: String) : WorkRow("banner:$id")
    data class CategoryHeader(val id: String, val title: String, val count: Int?, val expanded: Boolean) : WorkRow("category:$id")
    data class SectionLabel(val text: String) : WorkRow("label:$text")
    data class Work(val item: MissionItem, val nowMs: Long, val showAgent: Boolean) : WorkRow("work:${item.id}")
    data class NotConnectedCard(val title: String, val line: String, val canReschedule: Boolean) : WorkRow("not_connected")
    object LoadingMore : WorkRow("loading_more")
}

class MyWorkAdapter(
    private val onOpen: (MissionItem) -> Unit,
    private val onCall: (MissionItem) -> Unit,
    private val onBanner: (String) -> Unit,
    private val onOutcome: (MissionItem) -> Unit = {},
    private val onNotConnected: (reschedule: Boolean) -> Unit = {},
    private val onToggleSection: (String) -> Unit = {},
) : ListAdapter<WorkRow, RecyclerView.ViewHolder>(DIFF) {

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is WorkRow.Progress -> TYPE_PROGRESS
        is WorkRow.Banner -> TYPE_BANNER
        is WorkRow.CategoryHeader -> TYPE_CATEGORY_HEADER
        is WorkRow.SectionLabel -> TYPE_LABEL
        is WorkRow.Work -> TYPE_WORK
        is WorkRow.NotConnectedCard -> TYPE_NOT_CONNECTED
        WorkRow.LoadingMore -> TYPE_MORE
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_PROGRESS -> ProgressHolder(ItemMyWorkProgressBinding.inflate(inflater, parent, false))
            TYPE_BANNER -> BannerHolder(ItemMyWorkBannerBinding.inflate(inflater, parent, false))
            TYPE_CATEGORY_HEADER -> CategoryHeaderHolder(ItemMyWorkSectionHeaderBinding.inflate(inflater, parent, false))
            TYPE_WORK -> WorkHolder(ItemMyWorkBinding.inflate(inflater, parent, false))
            TYPE_NOT_CONNECTED -> NotConnectedHolder(ItemMyWorkNotConnectedBinding.inflate(inflater, parent, false))
            TYPE_LABEL -> object : RecyclerView.ViewHolder(TextView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setPadding(0, dp(parent, 16), 0, 0)
                setTextAppearance(com.manjugroups.m_connect.R.style.TextAppearance_Mconnect_LabelSmall)
                setTextColor(WorkChips.color(parent.context, com.manjugroups.m_connect.R.attr.colorForegroundMuted))
            }) {}
            else -> object : RecyclerView.ViewHolder(ProgressBar(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(parent, 56))
                isIndeterminate = true
                setPadding(0, dp(parent, 14), 0, dp(parent, 14))
            }) {}
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is WorkRow.Progress -> (holder as ProgressHolder).bind(row)
            is WorkRow.Banner -> (holder as BannerHolder).bind(row)
            is WorkRow.CategoryHeader -> (holder as CategoryHeaderHolder).bind(row)
            is WorkRow.Work -> (holder as WorkHolder).bind(row)
            is WorkRow.SectionLabel -> (holder.itemView as TextView).text = row.text
            is WorkRow.NotConnectedCard -> (holder as NotConnectedHolder).bind(row)
            WorkRow.LoadingMore -> Unit
        }
    }

    private class ProgressHolder(val b: ItemMyWorkProgressBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(row: WorkRow.Progress) {
            val c = row.counts
            b.tvWorkProgressTitle.text = row.title
            b.tvWorkProgressDone.text = "${c.completed} of ${c.goal} done"
            b.workProgressBar.setProgressCompat(c.progressPercent.coerceIn(0, 100), false)
            b.tvWorkProgressUrgent.visibility = if (c.urgentCount > 0) View.VISIBLE else View.GONE
            b.tvWorkProgressUrgent.text = "${c.urgentCount} urgent"
            b.tvWorkStatToCall.text = stat(c.summaryCounts["pendingWork"] ?: c.stageCounts["yet_to_call"] ?: 0, "To call")
            b.tvWorkStatFollowups.text = stat(c.summaryCounts["followup"] ?: 0, "Follow-ups due")
            b.tvWorkStatReview.text = stat(c.summaryCounts["reviewPending"] ?: 0, "Review pending")
            val day = row.day
            b.workDayRow.visibility = if (day == null) View.GONE else View.VISIBLE
            if (day != null) {
                b.tvWorkDayCalls.text = stat(day.calls, "Calls today")
                b.tvWorkDayAnswered.text = stat(day.answered, day.answerRate?.let { "Answered · $it%" } ?: "Answered")
                b.tvWorkDayOverdue.text = stat(day.followupsOverdue, "Overdue follow-ups")
            }
        }

        private fun stat(n: Int, label: String): CharSequence {
            val number = n.toString()
            return android.text.SpannableStringBuilder("$number\n$label").apply {
                setSpan(android.text.style.RelativeSizeSpan(1.45f), 0, number.length, 0)
                setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, number.length, 0)
                setSpan(
                    android.text.style.ForegroundColorSpan(
                        WorkChips.color(b.root.context, com.manjugroups.m_connect.R.attr.colorForegroundPrimary),
                    ),
                    0, number.length, 0,
                )
            }
        }
    }

    private inner class BannerHolder(val b: ItemMyWorkBannerBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(row: WorkRow.Banner) {
            b.tvWorkBannerTitle.text = row.title
            b.tvWorkBannerSub.text = row.subtitle
            b.root.setOnClickListener { onBanner(row.id) }
        }
    }

    private inner class CategoryHeaderHolder(val b: ItemMyWorkSectionHeaderBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(row: WorkRow.CategoryHeader) {
            b.ivSectionChevron.setImageResource(
                if (row.expanded) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right,
            )
            b.tvSectionTitle.text = row.title
            b.tvSectionCount.visibility = if (row.count != null) View.VISIBLE else View.GONE
            b.tvSectionCount.text = row.count?.toString().orEmpty()
            b.root.contentDescription = "${row.title}, ${if (row.expanded) "expanded" else "collapsed"}"
            b.root.setOnClickListener { onToggleSection(row.id) }
        }
    }

    private inner class WorkHolder(val b: ItemMyWorkBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(row: WorkRow.Work) {
            val item = row.item
            b.tvWorkFacebook.visibility = if (item.leadSource.equals("facebook", true)) View.VISIBLE else View.GONE
            b.tvWorkName.text = MyWorkFormat.displayName(item)
            val status = MyWorkFormat.statusChip(item)
            b.tvWorkStatus.visibility = if (status == null) View.GONE else View.VISIBLE
            status?.let { WorkChips.style(b.tvWorkStatus, it) }
            b.tvWorkDetail.text = MyWorkFormat.detailLine(item)
            val time = listOfNotNull(
                MyWorkFormat.timeLabel(item),
                MyWorkFormat.directionLabel(item),
                item.agentName?.takeIf { row.showAgent },
                item.agentScore?.takeIf { item.workState == "completed" }?.let { "Agent %.1f".format(it) },
            )
            b.tvWorkTime.visibility = if (time.isEmpty()) View.GONE else View.VISIBLE
            b.tvWorkTime.text = time.joinToString(" · ")
            WorkChips.fill(b.workChips, listOf(MyWorkFormat.stateChip(item, row.nowMs)) + MyWorkFormat.extraChips(item))
            val callable = MyWorkFormat.canCall(item)
            b.btnWorkCall.visibility = if (callable) View.VISIBLE else View.GONE
            b.btnWorkCall.contentDescription = "Call ${MyWorkFormat.displayName(item)}"
            b.btnWorkCall.setOnClickListener { onCall(item) }
            val outcome = item.workState == "outcome_pending" && (item.leadId ?: item.coreLeadId) != null
            b.btnWorkOutcome.visibility = if (outcome) View.VISIBLE else View.GONE
            b.btnWorkOutcome.setOnClickListener { onOutcome(item) }
            b.root.setOnClickListener { onOpen(item) }
        }
    }

    private inner class NotConnectedHolder(val b: ItemMyWorkNotConnectedBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(row: WorkRow.NotConnectedCard) {
            b.tvNotConnectedTitle.text = row.title
            b.tvNotConnectedLine.text = row.line
            b.btnNotConnectedReschedule.visibility = if (row.canReschedule) View.VISIBLE else View.GONE
            b.btnNotConnectedReschedule.setOnClickListener { onNotConnected(true) }
            b.btnNotConnectedDone.setOnClickListener { onNotConnected(false) }
        }
    }

    companion object {
        private const val TYPE_CATEGORY_HEADER = 7
        private const val TYPE_NOT_CONNECTED = 6
        private const val TYPE_PROGRESS = 1
        private const val TYPE_BANNER = 2
        private const val TYPE_WORK = 3
        private const val TYPE_MORE = 4
        private const val TYPE_LABEL = 5

        private fun dp(v: View, n: Int) = (n * v.resources.displayMetrics.density).toInt()

        private val DIFF = object : DiffUtil.ItemCallback<WorkRow>() {
            override fun areItemsTheSame(a: WorkRow, b: WorkRow) = a.key == b.key
            override fun areContentsTheSame(a: WorkRow, b: WorkRow) = a == b
        }
    }
}
