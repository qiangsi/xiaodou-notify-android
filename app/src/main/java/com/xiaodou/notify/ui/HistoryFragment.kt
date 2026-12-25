package com.xiaodou.notify.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import com.google.android.material.chip.Chip
import com.google.android.material.datepicker.MaterialDatePicker
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.xiaodou.notify.XiaodouApp
import com.xiaodou.notify.R
import com.xiaodou.notify.data.NotificationEntity
import com.xiaodou.notify.data.Result
import com.xiaodou.notify.databinding.FragmentHistoryBinding
import com.xiaodou.notify.util.DecryptCache
import com.xiaodou.notify.util.PerfTracer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class HistoryFragment : Fragment() {

    private var _binding: FragmentHistoryBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: NotificationAdapter
    private var keyword = ""
    private var filter = FILTER_ALL
    private var searchJob: Job? = null
    /**
     * v1.7.26：合并消费队列（CONFLATED）。
     * 旧实现每条通知写库都 applyJob?.cancel() 再重算，库内 25068 条历史时单次全表
     * 解密+分组+DiffUtil 需要数秒，而通知写库间隔远短于此，导致重算永远算不完、
     * adapter 一直停在 0 条（饥饿）。现在写库只发一个「脏」信号，单一消费者顺序
     * 算完当前帧后再合并执行下一次，保证无论写多频繁都必然有结果渲染出来。
     */
    private val renderSignal = Channel<Unit>(Channel.CONFLATED)

    /** v1.7.26：首屏渲染窗口，避免一次解密/对比数万条；点「加载更多」递增 */
    private var renderLimit = 500

    /**
     * v1.7.23：MainActivity 用 show/hide 复用 Fragment，被 hide 的 Fragment 不会
     * 走 onDestroyView，viewLifecycleOwner 仍处于 STARTED，observeAll 的 Flow 会
     * 继续 collect。旧实现里即使历史页不可见，每条通知写库（insert + update +
     * 移除标记，收纳模式下一条通知 3~4 次写库）仍会触发全表解密 + 分组 + DiffUtil，
     * 后台线程持续吃 CPU/Gc，主线程拿不到时间片——这是「切到别的 tab 也卡、
     * 长期运行越来越卡」的隐藏元凶。隐藏时只更新快照 all，不做重算。
     */
    private var fragmentVisible = true

    // 时间轴与多维筛选
    private var selectedDay: String? = null // yyyy-MM-dd
    private var selectedType: String? = null // code/ongoing/media/normal
    private var app: XiaodouApp? = null

    companion object {
        const val FILTER_ALL = 0
        const val FILTER_KEPT = 1
        const val FILTER_FILTERED = 2
        /** 已学习样本：用户手动标注过（marked != null）的通知，用于回归 AI 学习成果 */
        const val FILTER_LEARNED = 3
        /** v1.7.5 待办收件箱：被推迟/手动加入的通知 */
        const val FILTER_TODO = 4

        private const val ARG_FILTER = "init_filter"

        /** 诊断用：最近一帧渲染条数 / 渲染上限 / 重算耗时（ms） */
        @Volatile
        @JvmStatic
        var lastRenderCount = 0
        @Volatile
        @JvmStatic
        var lastRenderLimit = 500
        @Volatile
        @JvmStatic
        var lastComputeMs = 0L

        /** v1.7.32：清空数据时同步清除明文解密缓存 */
        @JvmStatic
        fun clearDecryptCache() = DecryptCache.clear()

        /** 由统计页指标数字跳转进来时，带一个初始筛选维度 */
        fun newInstance(filter: Int = FILTER_ALL) = HistoryFragment().apply {
            arguments = Bundle().apply { putInt(ARG_FILTER, filter) }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentHistoryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        fragmentVisible = !isHidden
        app = requireActivity().application as XiaodouApp
        adapter = NotificationAdapter { item ->
            startActivity(Intent(requireContext(), NotificationDetailActivity::class.java).putExtra("id", item.id))
        }
        binding.recycler.layoutManager = LinearLayoutManager(requireContext())
        binding.recycler.adapter = adapter
        // v1.7.20 滑动流畅度：固定尺寸 + 扩大 ViewHolder 缓存，减少高速滑动时反复 inflate 卡片；
        // 关闭 change 动画，避免每次数据重发都触发整屏 item 动画。
        binding.recycler.setHasFixedSize(true)
        binding.recycler.setItemViewCacheSize(12)
        binding.recycler.recycledViewPool.setMaxRecycledViews(NotificationAdapter.TYPE_ENTRY, 24)
        (binding.recycler.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                keyword = s?.toString()?.trim() ?: ""
                debounceApply()
            }
        })

        // v1.7.6 待办收件箱首屏入口：复用统计页下钻的同一套筛选机制
        binding.cardTodoEntry.setOnClickListener {
            (activity as? MainActivity)?.openHistoryWithFilter(FILTER_TODO)
        }

        // v1.7.26：首屏只渲染最近 500 条，点此加载下一批，避免数万条全量重算饿死列表
        binding.btnLoadMore.setOnClickListener {
            renderLimit += 500
            applyList()
        }

        binding.chipFilter.setOnCheckedChangeListener { _, checkedId ->
            filter = when (checkedId) {
                R.id.chip_kept -> FILTER_KEPT
                R.id.chip_filtered -> FILTER_FILTERED
                R.id.chip_learned -> FILTER_LEARNED
                R.id.chip_todo -> FILTER_TODO
                else -> FILTER_ALL
            }
            applyList()
        }

        // 统计页数字跳转：按传入的初始维度选中对应 chip（singleSelection 会自动取消其它）
        when (arguments?.getInt(ARG_FILTER, FILTER_ALL) ?: FILTER_ALL) {
            FILTER_KEPT -> binding.chipKept.isChecked = true
            FILTER_FILTERED -> binding.chipFiltered.isChecked = true
            FILTER_LEARNED -> binding.chipLearned.isChecked = true
            FILTER_TODO -> binding.chipTodo.isChecked = true
            else -> binding.chipAll.isChecked = true
        }
        // 「已学习样本 / 待办」在右侧，确保跳转过来时能看见被选中的 chip
        if (filter == FILTER_LEARNED || filter == FILTER_TODO) {
            binding.filterScroll.post { binding.filterScroll.fullScroll(View.FOCUS_RIGHT) }
        }

        // 日期选择（FR-H3）
        binding.chipDate.setOnClickListener { showDatePicker() }
        binding.chipDate.setOnCloseIconClickListener {
            selectedDay = null
            binding.chipDate.text = getString(R.string.history_date_pick)
            applyList()
        }

        // 类型筛选（FR-H2）
        binding.chipType.setOnClickListener { showTypePicker() }
        binding.chipType.setOnCloseIconClickListener {
            selectedType = null
            binding.chipType.text = getString(R.string.search_type_all)
            applyList()
        }

        observeHistory()
    }

    /**
     * v1.7.26：历史页 0 条的终极修复。
     * 旧实现每次写库都 cancel 正在跑的重算再重来；库内 25068 条时单次全表解密
     * （叠加 DecryptCache 的 sorted 淘汰退化）需数秒，写库间隔远短于此，
     * 于是每一帧都被取消，adapter 永远停在 0 条。
     * 现在改为：Flow 只更新快照 + 发「脏」信号，单一消费者顺序算完当前帧后再
     * 合并处理后续信号，保证任何写库频率下都必然有结果渲染出来。
     */
    private fun observeHistory() {
        viewLifecycleOwner.lifecycleScope.launch {
            // v1.7.32：只观察最新窗口，不再把全表 25068 条密文反复重发进内存
            app!!.database.notificationDao().observePaged(500)
                .conflate()
                .collect { list ->
                    PerfTracer.event("observePaged-emit", "rows=${list.size}")
                    if (fragmentVisible) applyList()
                }
        }
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
            for (signal in renderSignal) {
                if (!fragmentVisible || _binding == null) continue
                computeAndRender()
            }
        }
    }

    /** 由 MainActivity 通知栏点击入口调用：强制可见并直读一次数据库快照 */
    fun refreshVisible() {
        fragmentVisible = true
        if (_binding != null) reloadSnapshot()
    }

    override fun onResume() {
        super.onResume()
        fragmentVisible = true
        if (_binding != null) reloadSnapshot()
    }

    /**
     * v1.7.25：回到前台时直接读一次数据库首帧快照，绕开 Room Flow 可能的停摆/丢帧。
     * 只有当库内条数与当前快照不一致（或首次加载）才覆盖 all，避免正常增量更新时
     * 反复全表读取；随后照常触发 applyList。
     */
    private var reloadJob: Job? = null
    private fun reloadSnapshot() {
        val a = app ?: return
        reloadJob?.cancel()
        reloadJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
            // v1.7.32：保底直读一次窗口快照（不再全表），随后触发单一消费者重算
            try { a.database.notificationDao().observePaged(renderLimit).first() } catch (e: Exception) { return@launch }
            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null || !fragmentVisible) return@withContext
                applyList()
            }
        }
    }

    /**
     * v1.7.23：show/hide 复用 Fragment 时，被隐藏的 Fragment 不会回调
     * onPause/onStop，viewLifecycleOwner 仍在收集全表 Flow。这里显式跟踪可见性，
     * 隐藏时取消进行中的重算（省 CPU），重新可见时用最新快照重算一次。
     */
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        fragmentVisible = !hidden
        if (!hidden && _binding != null) {
            reloadSnapshot()
        }
    }

    /**
     * 由统计页下钻调用（Fragment 被复用时不重建，故不能只靠 newInstance 的 arguments）。
     * 直接选中对应 chip 并触发重算；chip 的 checked 监听会改 filter 并 applyList。
     */
    fun applyIncomingFilter(newFilter: Int) {
        if (_binding == null) {
            arguments = Bundle().apply { putInt(ARG_FILTER, newFilter) }
            return
        }
        when (newFilter) {
            FILTER_KEPT -> binding.chipKept.isChecked = true
            FILTER_FILTERED -> binding.chipFiltered.isChecked = true
            FILTER_LEARNED -> binding.chipLearned.isChecked = true
            FILTER_TODO -> binding.chipTodo.isChecked = true
            else -> binding.chipAll.isChecked = true
        }
        if (newFilter == FILTER_LEARNED || newFilter == FILTER_TODO) {
            binding.filterScroll.post { binding.filterScroll.fullScroll(View.FOCUS_RIGHT) }
        }
        if (filter != newFilter) applyList()
    }

    private fun showDatePicker() {
        val picker = MaterialDatePicker.Builder.datePicker()
            .setTitleText(R.string.history_date_pick)
            .setSelection(MaterialDatePicker.todayInUtcMilliseconds())
            .build()
        picker.addOnPositiveButtonClickListener { utc ->
            // 用 UTC 日历取年月日，避免时区偏移导致错一天
            val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
            cal.timeInMillis = utc
            selectedDay = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date(utc))
            binding.chipDate.text = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(cal.time)
            applyList()
        }
        picker.show(parentFragmentManager, "date_picker")
    }

    private fun showTypePicker() {
        val types = arrayOf(
            getString(R.string.search_type_all) to null,
            getString(R.string.search_type_code) to "code",
            getString(R.string.search_type_ongoing) to "ongoing",
            getString(R.string.search_type_media) to "media",
            getString(R.string.search_type_normal) to "normal",
            getString(R.string.search_type_feedback) to com.xiaodou.notify.engine.FeedbackNoticeFilter.CATEGORY
        )
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.search_type_all)
            .setItems(types.map { it.first }.toTypedArray()) { _, which ->
                selectedType = types[which].second
                binding.chipType.text = types[which].first
                binding.chipType.isCloseIconVisible = selectedType != null
                applyList()
            }
            .show()
    }

    private fun debounceApply() {
        searchJob?.cancel()
        searchJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(150)
            applyList()
        }
    }

    /** 请求一次重算：只发合并信号，绝不取消正在跑的重算（避免饥饿） */
    private fun applyList() {
        renderSignal.trySend(Unit)
    }

    /**
     * 列表重算：筛选 / 解密 / 分组排序全部放到 Dispatchers.Default 后台线程，
     * 只把最终渲染结果切回主线程。由单一消费者顺序调用，不会被写库频繁打断。
     *
     * v1.7.26：概览计数仍基于全量可见记录，但「解密+分组+DiffUtil」只作用于
     * 最近 renderLimit 条；超出时显示「加载更多历史」按钮，按需递增窗口。
     */
    private suspend fun computeAndRender() {
        // 捕获本次请求的参数快照，避免计算期间被后续交互改写
        val a = app ?: return
        val dao = a.database.notificationDao()
        val currentFilter = filter
        val currentDay = selectedDay
        val currentType = selectedType
        val currentKeyword = keyword
        val showFeedback = a.prefs.showFeedbackNotices
        val todoIds = a.prefs.todoIdSet()
        val limit = renderLimit

        PerfTracer.event("applyList-start", "limit=$limit filter=$currentFilter kw=${currentKeyword.length}")
        val t0 = System.nanoTime()

        // v1.7.32：概览计数下推 SQL 单条聚合，不再遍历全表内存
        val summary = try { dao.summaryVisible(showFeedback) } catch (e: Exception) { return }
        val kept = summary.kept
        val filtered = summary.total - kept
        val learned = summary.learned
        val todoCount = try { dao.byIds(todoIds.take(400).toList()).size } catch (e: Exception) { 0 }
        currentCoroutineContext().ensureActive()

        // 日期窗（本地时区自然日）下推 SQL
        var from = 0L
        var to = 0L
        if (currentDay != null) {
            val parts = currentDay.split("-").mapNotNull { it.toIntOrNull() }
            if (parts.size == 3) {
                val cal = Calendar.getInstance().apply {
                    set(parts[0], parts[1] - 1, parts[2], 0, 0, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                from = cal.timeInMillis
                to = from + 86_400_000L
            }
        }
        val resultArg: String? = if (currentFilter == FILTER_KEPT) Result.KEPT else null
        val excludeKept = currentFilter == FILTER_FILTERED
        val onlyLearned = currentFilter == FILTER_LEARNED

        val visible: List<NotificationEntity>
        val totalMatched: Int
        val searchCapped: Boolean
        if (currentFilter == FILTER_TODO) {
            val todoList = try { dao.byIds(todoIds.toList()) } catch (e: Exception) { emptyList() }
                .filter { showFeedback || it.category != com.xiaodou.notify.engine.FeedbackNoticeFilter.CATEGORY }
                .filter { currentType == null || it.category == currentType }
                .filter { from == 0L || it.timestamp in from until to }
            totalMatched = todoList.size
            visible = todoList.take(limit)
            searchCapped = false
        } else if (currentKeyword.isNotEmpty()) {
            // 密文无法 SQL LIKE：分批限量解密扫描（最多 3000 条），避免全表解密卡死
            val kw = currentKeyword.lowercase()
            val found = mutableListOf<NotificationEntity>()
            val cap = 3000
            var offset = 0
            while (offset < cap) {
                val batch = try {
                    dao.queryFiltered(
                        showFeedback, resultArg, excludeKept, currentType, onlyLearned,
                        from, to, 500, offset
                    )
                } catch (e: Exception) { break }
                if (batch.isEmpty()) break
                for (item in batch) {
                    val (title, text) = DecryptCache.plain(item)
                    if (item.appName.lowercase().contains(kw) ||
                        item.packageName.lowercase().contains(kw) ||
                        title.lowercase().contains(kw) ||
                        text.lowercase().contains(kw) ||
                        (item.filterReason ?: "").lowercase().contains(kw)
                    ) found.add(item)
                }
                offset += batch.size
                currentCoroutineContext().ensureActive()
                if (batch.size < 500) break
            }
            searchCapped = offset >= cap
            totalMatched = found.size
            visible = found.take(limit)
        } else {
            totalMatched = try {
                dao.countFiltered(showFeedback, resultArg, excludeKept, currentType, onlyLearned, from, to)
            } catch (e: Exception) { 0 }
            visible = try {
                dao.queryFiltered(showFeedback, resultArg, excludeKept, currentType, onlyLearned, from, to, limit, 0)
            } catch (e: Exception) { emptyList() }
            searchCapped = false
        }
        currentCoroutineContext().ensureActive()

        val hasMore = totalMatched > visible.size
        val grouped = NotificationAdapter.group(visible, groupByDay = currentDay == null)
        currentCoroutineContext().ensureActive()
        val diff = adapter.computeDiff(grouped)
        currentCoroutineContext().ensureActive()

        val ms = (System.nanoTime() - t0) / 1_000_000f
        lastComputeMs = ms.toLong()
        lastRenderCount = visible.size
        lastRenderLimit = limit
        PerfTracer.event("applyList-compute", "${String.format("%.1f", ms)} ms")

        withContext(Dispatchers.Main) {
            if (!isAdded || _binding == null || !fragmentVisible) return@withContext
            adapter.applyDiff(grouped, diff)
            binding.tvCount.text = getString(
                R.string.history_count_summary, kept, filtered, learned
            )
            // v1.7.6 待办入口：副文案与角标随待办数量实时变化，0 项时弱化显示
            binding.tvTodoEntrySub.text = if (todoCount > 0)
                getString(R.string.todo_inbox_pending, todoCount)
            else getString(R.string.todo_inbox_empty)
            binding.tvTodoBadge.visibility = if (todoCount > 0) View.VISIBLE else View.GONE
            if (todoCount > 0) {
                binding.tvTodoBadge.text = if (todoCount > 99) "99+" else todoCount.toString()
            }
            binding.cardTodoEntry.alpha = if (todoCount > 0) 1f else 0.72f

            binding.btnLoadMore.visibility = if (hasMore) View.VISIBLE else View.GONE
            if (hasMore) {
                val scopeNote = if (searchCapped) "（搜索最新 3000 条）" else ""
                binding.btnLoadMore.text = "加载更多历史（已显示 ${visible.size} / $totalMatched 条$scopeNote）"
            }

            binding.tvEmpty.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
            binding.tvEmpty.text = if (currentDay != null || currentType != null ||
                currentKeyword.isNotEmpty() || currentFilter != FILTER_ALL)
                getString(R.string.history_no_result) else getString(R.string.empty_history)
        }
    }

    override fun onDestroyView() {
        searchJob?.cancel()
        super.onDestroyView()
        _binding = null
    }
}
