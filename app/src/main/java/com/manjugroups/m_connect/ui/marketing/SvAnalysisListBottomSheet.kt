package com.manjugroups.m_connect.ui.marketing

import android.animation.ObjectAnimator
import android.app.Dialog
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.os.bundleOf
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.manjugroups.m_connect.R
import com.manjugroups.m_connect.auth.SessionManager
import com.manjugroups.m_connect.databinding.BottomSheetSvAnalysisListBinding
import com.manjugroups.m_connect.databinding.ItemSvAnalysisLoadMoreBinding
import com.manjugroups.m_connect.databinding.ItemSvAnalysisRowBinding
import com.manjugroups.m_connect.network.GeoTrackApi
import com.manjugroups.m_connect.network.SvAnalysisRow
import com.manjugroups.m_connect.ui.common.ButtonLoader
import com.manjugroups.m_connect.ui.common.Floater
import com.manjugroups.m_connect.ui.common.SkeletonLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import retrofit2.HttpException

/**
 * SV Analysis: the SVs behind one tapped count, read only now (limit 50,
 * "Load more" asks again with 50 more, up to the server's 200). Closing it
 * returns to the counts unchanged; nothing on the counts screen reloads.
 */
class SvAnalysisListBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetSvAnalysisListBinding? = null

    private val api by lazy { GeoTrackApi.create() }
    private val session by lazy { SessionManager(requireContext()) }

    private lateinit var selection: SvAnalysisSelection
    private var date: String = ""
    private var projectId: String? = null

    /** The limit of the rows on screen. */
    private var limit = SvAnalysisRules.PAGE_SIZE
    private var loadJob: Job? = null
    private var skeleton: ObjectAnimator? = null
    private val adapter = RowsAdapter { loadMore() }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        BottomSheetDialog(requireContext(), theme)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = BottomSheetSvAnalysisListBinding.inflate(inflater, container, false)
        return _binding!!.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val args = requireArguments()
        date = args.getString(ARG_DATE).orEmpty()
        projectId = args.getString(ARG_PROJECT_ID)
        val avpKey = args.getString(ARG_AVP_KEY)
        selection = SvAnalysisSelection(
            bucket = SvAnalysisBucket.fromKey(args.getString(ARG_BUCKET)),
            avpKey = avpKey,
            avpName = if (avpKey != null) args.getString(ARG_AVP_NAME) else null,
            count = args.getInt(ARG_COUNT),
        )

        val b = _binding ?: return
        b.tvSvListTitle.text = SvAnalysisRules.sheetTitle(selection, selection.count)
        b.tvSvListSubtitle.text = SvAnalysisRules.sheetSubtitle(date, args.getString(ARG_PROJECT_NAME))
        b.btnSvListClose.setOnClickListener { dismissAllowingStateLoss() }
        b.btnSvListRetry.setOnClickListener { load(limit) }
        b.rvSvList.layoutManager = LinearLayoutManager(requireContext())
        adapter.submit(emptyList(), canLoadMore = false)
        b.rvSvList.adapter = adapter
        limit = SvAnalysisRules.PAGE_SIZE
        load(SvAnalysisRules.PAGE_SIZE)
    }

    override fun onStart() {
        super.onStart()
        // Most of the screen, opened fully, so the list area below the header
        // is a fixed size whether it holds 1 row or 200.
        val sheet = (dialog as? BottomSheetDialog)
            ?.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet) ?: return
        val height = (resources.displayMetrics.heightPixels * SHEET_HEIGHT_FRACTION).toInt()
        sheet.layoutParams?.let { params ->
            params.height = height
            sheet.layoutParams = params
        }
        view?.let { root ->
            root.layoutParams?.let { params ->
                params.height = ViewGroup.LayoutParams.MATCH_PARENT
                root.layoutParams = params
            }
        }
        // The root draws its own rounded card.
        sheet.setBackgroundColor(Color.TRANSPARENT)
        BottomSheetBehavior.from(sheet).apply {
            skipCollapsed = true
            peekHeight = height
            state = BottomSheetBehavior.STATE_EXPANDED
        }
    }

    override fun onDestroyView() {
        skeleton?.cancel()
        skeleton = null
        loadJob = null
        _binding?.rvSvList?.adapter = null
        _binding = null
        super.onDestroyView()
    }

    // ── Loading ──

    private fun loadMore() {
        val next = SvAnalysisRules.nextLimit(limit) ?: return
        load(next)
    }

    private fun load(requestLimit: Int) {
        val b = _binding ?: return
        loadJob?.cancel()
        val firstPage = adapter.rows.isEmpty()
        hideState()
        if (firstPage) {
            skeleton?.cancel()
            b.svListSkeleton.visibility = View.VISIBLE
            skeleton = SkeletonLoader.show(b.svListSkeleton, count = 3)
        } else {
            adapter.setLoadingMore(true)
        }
        val query = SvAnalysisRules.listQuery(date, projectId, selection, requestLimit)
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val outcome = try {
                Result.success(
                    api.getSvAnalysisList(
                        session.bearerToken,
                        date = query.date,
                        projectId = query.projectId,
                        bucket = query.bucket,
                        avpKey = query.avpKey,
                        limit = query.limit,
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            val nb = _binding ?: return@launch
            stopSkeleton()
            val response = outcome.getOrNull()?.takeIf { it.success != false }
            if (response != null) {
                limit = query.limit
                val rows = response.rows.orEmpty()
                nb.tvSvListTitle.text = SvAnalysisRules.sheetTitle(selection, response.total ?: rows.size)
                adapter.submit(rows, SvAnalysisRules.canLoadMore(response.hasMore, query.limit))
                if (rows.isEmpty()) showState(getString(R.string.sv_analysis_list_empty), retry = false)
                return@launch
            }
            val error = SvAnalysisRules.loadError((outcome.exceptionOrNull() as? HttpException)?.code())
            if (!firstPage && error != SvAnalysisRules.LoadError.NO_ACCESS) {
                // Keep the rows already shown; the button is there to try again.
                adapter.setLoadingMore(false)
                Floater.error(getString(R.string.sv_analysis_list_failed))
                return@launch
            }
            adapter.submit(emptyList(), canLoadMore = false)
            if (error == SvAnalysisRules.LoadError.NO_ACCESS) {
                showState(getString(R.string.sv_analysis_no_access), retry = false)
            } else {
                showState(getString(R.string.sv_analysis_list_failed), retry = true)
            }
        }
    }

    private fun stopSkeleton() {
        skeleton?.cancel()
        skeleton = null
        _binding?.svListSkeleton?.let {
            it.removeAllViews()
            it.alpha = 1f
            it.visibility = View.GONE
        }
    }

    private fun showState(text: String, retry: Boolean) {
        val b = _binding ?: return
        b.tvSvListState.text = text
        b.btnSvListRetry.visibility = if (retry) View.VISIBLE else View.GONE
        b.svListState.visibility = View.VISIBLE
    }

    private fun hideState() {
        _binding?.svListState?.visibility = View.GONE
    }

    // ── Rows ──

    private class RowsAdapter(
        private val onLoadMore: () -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        var rows: List<SvAnalysisRow> = emptyList()
            private set
        private var showMore = false
        private var loadingMore = false

        @android.annotation.SuppressLint("NotifyDataSetChanged")
        fun submit(rows: List<SvAnalysisRow>, canLoadMore: Boolean) {
            this.rows = rows
            showMore = canLoadMore
            loadingMore = false
            notifyDataSetChanged()
        }

        fun setLoadingMore(loading: Boolean) {
            if (!showMore || loadingMore == loading) return
            loadingMore = loading
            notifyItemChanged(rows.size)
        }

        override fun getItemCount(): Int = rows.size + if (showMore) 1 else 0

        override fun getItemViewType(position: Int): Int = if (position < rows.size) TYPE_ROW else TYPE_MORE

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == TYPE_ROW) {
                RowHolder(ItemSvAnalysisRowBinding.inflate(inflater, parent, false))
            } else {
                MoreHolder(ItemSvAnalysisLoadMoreBinding.inflate(inflater, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (holder) {
                is RowHolder -> holder.bind(rows[position])
                is MoreHolder -> {
                    val button = holder.binding.btnSvListLoadMore
                    ButtonLoader.set(
                        button,
                        loadingMore,
                        button.context.getString(R.string.sv_analysis_loading_more),
                    )
                    button.setOnClickListener { if (!loadingMore) onLoadMore() }
                }
            }
        }

        private class RowHolder(private val binding: ItemSvAnalysisRowBinding) :
            RecyclerView.ViewHolder(binding.root) {

            fun bind(row: SvAnalysisRow) {
                binding.tvSvRowName.text = SvAnalysisRules.customerName(row)
                val bucket = SvAnalysisRules.rowBucket(row)
                binding.tvSvRowStatus.visibility = if (bucket != null) View.VISIBLE else View.GONE
                if (bucket != null) {
                    binding.tvSvRowStatus.text = bucket.shortLabel
                    SvAnalysisColors.stylePill(binding.tvSvRowStatus, bucket)
                }
                binding.tvSvRowContact.showOrHide(SvAnalysisRules.contactLine(row))
                binding.tvSvRowProject.showOrHide(SvAnalysisRules.projectLine(row))
                binding.tvSvRowPeople.showOrHide(SvAnalysisRules.peopleLine(row))
            }

            private fun android.widget.TextView.showOrHide(value: String?) {
                text = value
                visibility = if (value == null) View.GONE else View.VISIBLE
            }
        }

        private class MoreHolder(val binding: ItemSvAnalysisLoadMoreBinding) :
            RecyclerView.ViewHolder(binding.root)

        private companion object {
            const val TYPE_ROW = 0
            const val TYPE_MORE = 1
        }
    }

    companion object {
        private const val ARG_DATE = "date"
        private const val ARG_PROJECT_ID = "project_id"
        private const val ARG_PROJECT_NAME = "project_name"
        private const val ARG_BUCKET = "bucket"
        private const val ARG_AVP_KEY = "avp_key"
        private const val ARG_AVP_NAME = "avp_name"
        private const val ARG_COUNT = "count"
        private const val SHEET_HEIGHT_FRACTION = 0.85f

        internal fun newInstance(
            date: String,
            projectId: String?,
            projectName: String?,
            selection: SvAnalysisSelection,
        ) = SvAnalysisListBottomSheet().apply {
            arguments = bundleOf(
                ARG_DATE to date,
                ARG_PROJECT_ID to projectId,
                ARG_PROJECT_NAME to projectName,
                ARG_BUCKET to selection.bucket?.key,
                ARG_AVP_KEY to selection.avpKey,
                ARG_AVP_NAME to selection.avpName,
                ARG_COUNT to selection.count,
            )
        }
    }
}
