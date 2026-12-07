package com.manjugroups.m_connect.ui.marketing

import android.animation.ObjectAnimator
import android.app.DatePickerDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.annotation.AttrRes
import androidx.annotation.ColorRes
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.manjugroups.m_connect.MainActivity
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.databinding.FragmentSvAnalysisBinding
import com.manjugroups.m_connect.databinding.ItemSvAnalysisAvpBinding
import com.manjugroups.m_connect.databinding.ItemSvAnalysisStatusCardBinding
import com.manjugroups.m_connect.network.GeoTrackApi
import com.manjugroups.m_connect.network.MarketingProject
import com.manjugroups.m_connect.network.SvAnalysisSummaryResponse
import com.manjugroups.m_connect.ui.common.Floater
import com.manjugroups.m_connect.ui.common.SearchableOption
import com.manjugroups.m_connect.ui.common.SearchableSelectionDialog
import com.manjugroups.m_connect.ui.common.SkeletonLoader
import com.manjugroups.m_connect.ui.common.setupPullToRefresh
import com.manjugroups.m_connect.ui.common.showOnce
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import retrofit2.HttpException

/**
 * SV Analysis (read-only): the phone copy of the web Site Visit Analysis page.
 * For one day (IST, today by default) and an optional project it shows the
 * SVs by status and per AVP. Every count opens [SvAnalysisListBottomSheet],
 * which is the only place the SV list is read.
 *
 * Network: exactly one summary call per (day, project) change or pull. The
 * project list is read only when the project picker is first tapped (then kept
 * in memory for [SvAnalysisRules.PROJECTS_TTL_MS]). Changing a filter cancels
 * the summary call in flight. The last
 * summary per (staff, day, project) is kept in memory so a re-open paints the
 * counts at once and refreshes quietly. No polling.
 *
 * Who sees what is decided by the server; the screen shows what it gets.
 */
class SvAnalysisFragment : Fragment() {

    private var _binding: FragmentSvAnalysisBinding? = null
    private val binding get() = _binding!!

    private val api by lazy { GeoTrackApi.create() }
    private lateinit var session: SessionManager

    /** YYYY-MM-DD; today in India on open. */
    private var date: String = ""
    /** null = all projects. */
    private var projectId: String? = null
    private var projectName: String? = null

    /** The summary on screen and the (staff, day, project) key it belongs to. */
    private var shown: SvAnalysisSummaryResponse? = null
    private var shownKey: String? = null

    private var summaryJob: Job? = null
    private var projectsJob: Job? = null
    /** Open the project picker once the list being fetched arrives. */
    private var openPickerWhenLoaded = false
    private var gridPulse: ObjectAnimator? = null
    private var avpSkeleton: ObjectAnimator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        date = savedInstanceState?.getString(STATE_DATE)
            ?: SvAnalysisRules.istToday(System.currentTimeMillis())
        projectId = savedInstanceState?.getString(STATE_PROJECT_ID)
        projectName = savedInstanceState?.getString(STATE_PROJECT_NAME)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        session = SessionManager(requireContext())
        _binding = FragmentSvAnalysisBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        bindCards()
        renderFilters()
        binding.btnSvAnalysisDate.setOnClickListener { pickDate() }
        binding.btnSvAnalysisProject.setOnClickListener { pickProject() }
        binding.svAnalysisRefresh.setupPullToRefresh { loadSummary() }
        // Opening the screen is one read: the counts. The project list is read
        // only when the project picker is tapped (see pickProject).
        loadSummary()
    }

    override fun onResume() {
        super.onResume()
        (activity as? MainActivity)?.let {
            it.setTopBarAppearance(Color.WHITE, true)
            it.setTabBarVisible(false)
        }
    }

    override fun onPause() {
        (activity as? MainActivity)?.setTabBarVisible(true)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_DATE, date)
        outState.putString(STATE_PROJECT_ID, projectId)
        outState.putString(STATE_PROJECT_NAME, projectName)
    }

    override fun onDestroyView() {
        stopSkeletons()
        summaryJob = null
        projectsJob = null
        openPickerWhenLoaded = false
        _binding = null
        super.onDestroyView()
    }

    // ── Cards ──

    private fun statusCards(): List<Pair<SvAnalysisBucket, ItemSvAnalysisStatusCardBinding>> = listOf(
        SvAnalysisBucket.PENDING to binding.cardSvPending,
        SvAnalysisBucket.SCHEDULED to binding.cardSvScheduled,
        SvAnalysisBucket.ENROUTE to binding.cardSvEnroute,
        SvAnalysisBucket.ONSITE to binding.cardSvOnsite,
        SvAnalysisBucket.COUNSELLING to binding.cardSvCounselling,
        SvAnalysisBucket.COMPLETED to binding.cardSvCompleted,
        SvAnalysisBucket.CANCELLED to binding.cardSvCancelled,
    )

    private fun bindCards() {
        val ctx = requireContext()
        statusCards().forEach { (bucket, card) ->
            card.svStatusLabel.text = bucket.label
            card.svStatusDot.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(ctx, SvAnalysisColors.dot(bucket)))
            card.root.setOnClickListener {
                val counts = currentSummary() ?: return@setOnClickListener
                openList(SvAnalysisSelection.status(bucket, SvAnalysisRules.count(counts.counts, bucket)))
            }
        }
        binding.cardSvTotal.svStatusLabel.text = getString(R.string.sv_analysis_total)
        binding.cardSvTotal.svStatusDot.backgroundTintList =
            ColorStateList.valueOf(themeColor(ctx, R.attr.colorForegroundPrimary))
        binding.cardSvTotal.root.setOnClickListener {
            val summary = currentSummary() ?: return@setOnClickListener
            openList(SvAnalysisSelection.total(totalOf(summary)))
        }
        clearCounts()
    }

    private fun clearCounts() {
        statusCards().forEach { (_, card) -> card.svStatusCount.text = DASH }
        binding.cardSvTotal.svStatusCount.text = DASH
    }

    private fun totalOf(summary: SvAnalysisSummaryResponse): Int =
        (summary.total ?: SvAnalysisBucket.entries.sumOf { SvAnalysisRules.count(summary.counts, it) })
            .coerceAtLeast(0)

    /** The summary on screen, only when it belongs to the current filters. */
    private fun currentSummary(): SvAnalysisSummaryResponse? =
        shown?.takeIf { shownKey == currentKey() }

    private fun currentKey(): String = SvAnalysisRules.summaryKey(session.staffId, date, projectId)

    // ── Loading ──

    private fun loadSummary() {
        if (_binding == null) return
        // A filter change (or a pull) replaces the read still in flight.
        summaryJob?.cancel()
        val key = currentKey()
        val requestDate = date
        val requestProject = projectId
        val cached = summaryMemo.get(key)
        hideNotice()
        if (cached != null) {
            // Paint the last counts for this day at once; refresh quietly below.
            if (cached !== shown || shownKey != key) render(cached, key)
        } else if (shownKey != key) {
            showLoading()
        }
        summaryJob = viewLifecycleOwner.lifecycleScope.launch {
            val outcome = try {
                Result.success(api.getSvAnalysisSummary(session.bearerToken, requestDate, requestProject))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            val b = _binding ?: return@launch
            if (key != currentKey()) return@launch
            b.svAnalysisRefresh.isRefreshing = false
            val summary = outcome.getOrNull()?.takeIf { it.success != false }
            if (summary != null) {
                summaryMemo.put(key, summary)
                render(summary, key)
                return@launch
            }
            val code = (outcome.exceptionOrNull() as? HttpException)?.code()
            showFailure(SvAnalysisRules.loadError(code))
        }
    }

    private fun showLoading() {
        val b = _binding ?: return
        stopSkeletons()
        shown = null
        shownKey = null
        b.svAnalysisContent.visibility = View.VISIBLE
        b.tvSvAnalysisPartial.visibility = View.GONE
        b.tvSvAnalysisEmpty.visibility = View.GONE
        clearCounts()
        gridPulse = SkeletonLoader.pulse(b.svAnalysisGrid)
        avpSkeleton = SkeletonLoader.show(b.svAnalysisAvpList, count = 2)
    }

    private fun stopSkeletons() {
        gridPulse?.cancel()
        gridPulse = null
        avpSkeleton?.cancel()
        avpSkeleton = null
        _binding?.let {
            it.svAnalysisGrid.alpha = 1f
            it.svAnalysisAvpList.alpha = 1f
        }
    }

    private fun showFailure(error: SvAnalysisRules.LoadError) {
        val b = _binding ?: return
        stopSkeletons()
        if (error == SvAnalysisRules.LoadError.NO_ACCESS) {
            shown = null
            shownKey = null
            b.svAnalysisAvpList.removeAllViews()
            b.svAnalysisContent.visibility = View.GONE
            showNotice(getString(R.string.sv_analysis_no_access))
            return
        }
        // 401 is handled by the app's session watchdog (it signs the user out);
        // anything else keeps whatever is on screen and asks for a pull.
        if (currentSummary() == null) {
            b.svAnalysisAvpList.removeAllViews()
            b.tvSvAnalysisEmpty.visibility = View.GONE
            clearCounts()
        }
        b.svAnalysisContent.visibility = View.VISIBLE
        showNotice(getString(R.string.sv_analysis_failed))
    }

    private fun showNotice(text: String) {
        val b = _binding ?: return
        b.tvSvAnalysisNotice.text = text
        b.tvSvAnalysisNotice.visibility = View.VISIBLE
    }

    private fun hideNotice() {
        _binding?.tvSvAnalysisNotice?.visibility = View.GONE
    }

    // ── Rendering ──

    private fun render(summary: SvAnalysisSummaryResponse, key: String) {
        val b = _binding ?: return
        stopSkeletons()
        shown = summary
        shownKey = key
        b.svAnalysisContent.visibility = View.VISIBLE
        b.tvSvAnalysisPartial.visibility = if (summary.truncated == true) View.VISIBLE else View.GONE
        statusCards().forEach { (bucket, card) ->
            card.svStatusCount.text = SvAnalysisRules.count(summary.counts, bucket).toString()
        }
        val total = totalOf(summary)
        b.cardSvTotal.svStatusCount.text = total.toString()
        renderAvps(summary, total)
    }

    private fun renderAvps(summary: SvAnalysisSummaryResponse, total: Int) {
        val b = _binding ?: return
        val list = b.svAnalysisAvpList
        list.removeAllViews()
        b.tvSvAnalysisEmpty.visibility = if (total == 0) View.VISIBLE else View.GONE
        val inflater = layoutInflater
        summary.avps.orEmpty().forEach { avp ->
            val item = ItemSvAnalysisAvpBinding.inflate(inflater, list, false)
            val name = SvAnalysisRules.avpName(avp)
            val key = SvAnalysisRules.avpKey(avp)
            val chips = SvAnalysisRules.chips(avp.counts)
            val avpTotal = (avp.total ?: chips.sumOf { it.second }).coerceAtLeast(0)
            item.tvSvAvpName.text = name
            item.btnSvAvpTotal.text = getString(R.string.sv_analysis_avp_total, avpTotal)
            item.btnSvAvpTotal.setOnClickListener {
                openList(SvAnalysisSelection.avpTotal(key, name, avpTotal))
            }
            chips.forEach { (bucket, count) ->
                item.svAvpChips.addView(chip(item.svAvpChips.context, bucket, count) {
                    openList(SvAnalysisSelection.avpStatus(key, name, bucket, count))
                })
            }
            item.svAvpChips.visibility = if (chips.isEmpty()) View.GONE else View.VISIBLE
            list.addView(item.root)
        }
    }

    /** "Scheduled 3": the status pill colours, tappable. */
    private fun chip(ctx: Context, bucket: SvAnalysisBucket, count: Int, onClick: () -> Unit): TextView =
        TextView(ctx).apply {
            layoutParams = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            text = SvAnalysisRules.chipText(bucket, count)
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 1
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            ResourcesCompat.getFont(ctx, R.font.inter_semibold)?.let { typeface = it }
            SvAnalysisColors.stylePill(this, bucket)
            val h = dp(ctx, 10)
            val v = dp(ctx, 6)
            setPadding(h, v, h, v)
            isClickable = true
            isFocusable = true
            foreground = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
                .let { a -> a.getDrawable(0).also { a.recycle() } }
            setOnClickListener { onClick() }
        }

    // ── Filters ──

    private fun renderFilters() {
        val b = _binding ?: return
        b.tvSvAnalysisDate.text = SvAnalysisRules.displayDate(date)
        b.tvSvAnalysisProject.text = projectName ?: getString(R.string.sv_analysis_all_projects)
    }

    private fun pickDate() {
        val parts = SvAnalysisRules.pickerParts(date)
            ?: SvAnalysisRules.pickerParts(SvAnalysisRules.istToday(System.currentTimeMillis()))
            ?: return
        DatePickerDialog(
            requireContext(),
            { _, year, month, day ->
                val picked = SvAnalysisRules.pickerDate(year, month, day)
                if (_binding == null || picked == date) return@DatePickerDialog
                date = picked
                renderFilters()
                loadSummary()
            },
            parts.first,
            parts.second,
            parts.third,
        ).show()
    }

    private fun pickProject() {
        val projects = cachedProjects()
        if (projects == null) {
            openPickerWhenLoaded = true
            loadProjects()
            return
        }
        val options = listOf(SearchableOption<MarketingProject?>(null, getString(R.string.sv_analysis_all_projects))) +
            projects.map { SearchableOption<MarketingProject?>(it, SvAnalysisRules.projectLabel(it)) }
        SearchableSelectionDialog.show(
            context = requireContext(),
            title = getString(R.string.sv_analysis_pick_project),
            options = options,
        ) { picked ->
            val pickedId = picked?.id
            if (_binding == null || pickedId == projectId) return@show
            projectId = pickedId
            projectName = picked?.let(SvAnalysisRules::projectLabel)
            renderFilters()
            loadSummary()
        }
    }

    private fun cachedProjects(): List<MarketingProject>? {
        val saved = projectsMemo.get(session.staffId.orEmpty()) ?: return null
        return saved.second.takeIf { SvAnalysisRules.projectsFresh(saved.first, System.currentTimeMillis()) }
    }

    /** The same project list the app's other pickers read (`api/marketing/projects`). */
    private fun loadProjects() {
        if (projectsJob?.isActive == true) return
        val staff = session.staffId.orEmpty()
        projectsJob = viewLifecycleOwner.lifecycleScope.launch {
            val projects = try {
                api.getMarketingProjects(session.bearerToken).takeIf { it.success }?.projects
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                null
            }
            if (projects != null) {
                projectsMemo.put(staff, System.currentTimeMillis() to SvAnalysisRules.sortProjects(projects))
            }
            if (_binding == null || !openPickerWhenLoaded) return@launch
            openPickerWhenLoaded = false
            if (projects != null) pickProject() else Floater.error(getString(R.string.sv_analysis_projects_failed))
        }
    }

    // ── List sheet ──

    private fun openList(selection: SvAnalysisSelection) {
        if (!SvAnalysisRules.opensList(selection.count)) return
        SvAnalysisListBottomSheet.newInstance(date, projectId, projectName, selection)
            .showOnce(childFragmentManager, LIST_SHEET_TAG)
    }

    companion object {
        private const val STATE_DATE = "sv_analysis_date"
        private const val STATE_PROJECT_ID = "sv_analysis_project_id"
        private const val STATE_PROJECT_NAME = "sv_analysis_project_name"
        private const val LIST_SHEET_TAG = "sv_analysis_list"
        private const val DASH = "–"

        /** Last summary per (staff, day, project), for an instant repaint on re-open. */
        private val summaryMemo = SvAnalysisMemo<SvAnalysisSummaryResponse>(maxEntries = 12)

        /** Sorted project list per staff, with when it was read. */
        private val projectsMemo = SvAnalysisMemo<Pair<Long, List<MarketingProject>>>(maxEntries = 2)

        fun newInstance(): SvAnalysisFragment = SvAnalysisFragment()

        internal fun themeColor(ctx: Context, @AttrRes attr: Int): Int {
            val tv = TypedValue()
            ctx.theme.resolveAttribute(attr, tv, true)
            return if (tv.resourceId != 0) ContextCompat.getColor(ctx, tv.resourceId) else tv.data
        }

        internal fun dp(ctx: Context, value: Int): Int =
            (value * ctx.resources.displayMetrics.density).toInt()
    }
}

/** The web page's status colours (values/colors_sv_analysis.xml). */
internal object SvAnalysisColors {

    @ColorRes
    fun dot(bucket: SvAnalysisBucket): Int = when (bucket) {
        SvAnalysisBucket.PENDING -> R.color.sv_analysis_pending_dot
        SvAnalysisBucket.SCHEDULED -> R.color.sv_analysis_scheduled_dot
        SvAnalysisBucket.ENROUTE -> R.color.sv_analysis_enroute_dot
        SvAnalysisBucket.ONSITE -> R.color.sv_analysis_onsite_dot
        SvAnalysisBucket.COUNSELLING -> R.color.sv_analysis_counselling_dot
        SvAnalysisBucket.COMPLETED -> R.color.sv_analysis_completed_dot
        SvAnalysisBucket.CANCELLED -> R.color.sv_analysis_cancelled_dot
    }

    @ColorRes
    private fun pill(bucket: SvAnalysisBucket): Int = when (bucket) {
        SvAnalysisBucket.PENDING -> R.color.sv_analysis_pending_pill
        SvAnalysisBucket.SCHEDULED -> R.color.sv_analysis_scheduled_pill
        SvAnalysisBucket.ENROUTE -> R.color.sv_analysis_enroute_pill
        SvAnalysisBucket.ONSITE -> R.color.sv_analysis_onsite_pill
        SvAnalysisBucket.COUNSELLING -> R.color.sv_analysis_counselling_pill
        SvAnalysisBucket.COMPLETED -> R.color.sv_analysis_completed_pill
        SvAnalysisBucket.CANCELLED -> R.color.sv_analysis_cancelled_pill
    }

    @ColorRes
    private fun text(bucket: SvAnalysisBucket): Int = when (bucket) {
        SvAnalysisBucket.PENDING -> R.color.sv_analysis_pending_text
        SvAnalysisBucket.SCHEDULED -> R.color.sv_analysis_scheduled_text
        SvAnalysisBucket.ENROUTE -> R.color.sv_analysis_enroute_text
        SvAnalysisBucket.ONSITE -> R.color.sv_analysis_onsite_text
        SvAnalysisBucket.COUNSELLING -> R.color.sv_analysis_counselling_text
        SvAnalysisBucket.COMPLETED -> R.color.sv_analysis_completed_text
        SvAnalysisBucket.CANCELLED -> R.color.sv_analysis_cancelled_text
    }

    /** A rounded status pill in [bucket]'s colours. */
    fun stylePill(view: TextView, bucket: SvAnalysisBucket) {
        val ctx = view.context
        view.background = GradientDrawable().apply {
            cornerRadius = SvAnalysisFragment.dp(ctx, 999).toFloat()
            setColor(ContextCompat.getColor(ctx, pill(bucket)))
        }
        view.setTextColor(ContextCompat.getColor(ctx, text(bucket)))
    }
}
