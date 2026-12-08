package com.xiaodou.notify.ui

import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.xiaodou.notify.R
import com.xiaodou.notify.data.NotificationEntity
import com.xiaodou.notify.data.Result
import com.xiaodou.notify.databinding.ItemNotificationBinding
import com.xiaodou.notify.util.DecryptCache
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 时间轴列表项：日期分隔头 或 通知。
 * v1.7.20 起 Entry 自带后台预解密的明文，主线程 onBind 零 Keystore 操作。
 */
sealed class TimelineItem {
    data class Header(val label: String, val key: String) : TimelineItem()
    data class Entry(
        val entity: NotificationEntity,
        val title: String,
        val text: String
    ) : TimelineItem()
}

class NotificationAdapter(
    private val onClick: (NotificationEntity) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    /** @Volatile：后台线程 computeDiff 读、主线程 applyDiff 写，保证跨线程可见 */
    @Volatile
    private var items: List<TimelineItem> = emptyList()
    private val iconCache = HashMap<String, Drawable?>()
    /** 时间显示格式化器复用，避免滚动时逐条 new */
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    companion object {
        const val TYPE_HEADER = 0
        const val TYPE_ENTRY = 1

        /**
         * 分组为时间轴条目。纯函数、无 UI 依赖，供 HistoryFragment 在后台线程预计算。
         * v1.7.20：解密也在这里（后台）完成并塞进 Entry，主线程 bind 时只 setText，
         * 彻底消除滚动时的 AES/Keystore 开销。list 需按时间倒序。
         */
        fun group(list: List<NotificationEntity>, groupByDay: Boolean): List<TimelineItem> {
            val dayKey = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            val dayLabel = SimpleDateFormat("yyyy年M月d日", Locale.getDefault())
            val result = mutableListOf<TimelineItem>()
            if (!groupByDay) {
                list.forEach { e ->
                    val p = DecryptCache.plain(e)
                    result += TimelineItem.Entry(e, p.first, p.second)
                }
            } else {
                val byDay = LinkedHashMap<String, MutableList<NotificationEntity>>()
                list.forEach { e ->
                    val k = dayKey.format(Date(e.timestamp))
                    byDay.getOrPut(k) { mutableListOf() }.add(e)
                }
                byDay.forEach { (_, entries) ->
                    val first = entries.first().timestamp
                    result += TimelineItem.Header(dayLabel.format(Date(first)), dayKey.format(Date(first)))
                    // SQL 已按 timestamp DESC 返回，组内天然倒序，不必每次全量排序；
                    // 仅在顺序异常（理论上不会）时才排序兜底，避免 O(n log n) 开销。
                    val ordered = if (entries.size > 1 && entries.first().timestamp < entries.last().timestamp)
                        entries.sortedByDescending { it.timestamp } else entries
                    ordered.forEach { e ->
                        val p = DecryptCache.plain(e)
                        result += TimelineItem.Entry(e, p.first, p.second)
                    }
                }
            }
            return result
        }
    }

    class HeaderVH(val view: View) : RecyclerView.ViewHolder(view) {
        val tvDate: TextView = view.findViewById(R.id.tv_date)
    }
    class EntryVH(val binding: ItemNotificationBinding) : RecyclerView.ViewHolder(binding.root)

    override fun getItemViewType(position: Int) = when (items[position]) {
        is TimelineItem.Header -> TYPE_HEADER
        is TimelineItem.Entry -> TYPE_ENTRY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return if (viewType == TYPE_HEADER) {
            HeaderVH(LayoutInflater.from(parent.context).inflate(R.layout.item_date_header, parent, false))
        } else {
            EntryVH(ItemNotificationBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is TimelineItem.Header -> (holder as HeaderVH).tvDate.text = item.label
            is TimelineItem.Entry -> bindEntry(holder as EntryVH, item)
        }
    }

    override fun getItemCount() = items.size

    private fun bindEntry(holder: EntryVH, item: TimelineItem.Entry) {
        val b = holder.binding
        val e = item.entity
        b.tvApp.text = e.appName
        b.tvTime.text = timeFmt.format(Date(e.timestamp))
        // 明文由后台 group() 预解密，主线程不再触碰 CryptoHelper / Keystore
        b.tvTitle.text = item.title
        b.tvText.text = item.text

        val filtered = e.result != Result.KEPT
        b.tvBadge.setText(if (filtered) R.string.badge_filtered else R.string.badge_kept)
        b.tvBadge.setBackgroundResource(if (filtered) R.drawable.bg_badge_filtered else R.drawable.bg_badge_kept)
        b.tvBadge.setTextColor(b.root.context.getColor(if (filtered) R.color.badge_filtered_text else R.color.badge_kept_text))
        b.tvReason.text = e.filterReason ?: ""

        if (e.score > 0 && !filtered) {
            b.tvScore.text = "骚扰 ${e.score}%"
            b.tvScore.setTextColor(b.root.context.getColor(if (e.score >= 70) R.color.score_high else if (e.score >= 40) R.color.score_mid else R.color.score_low))
        } else {
            b.tvScore.text = ""
        }
        b.root.setOnClickListener { onClick(e) }
        bindAppIcon(b, e.packageName)
    }

    /**
     * 应用图标：缓存避免滚动时重复查询 PackageManager。
     * v1.7.20 关键修复：旧 getOrPut 遇到 null 结果不会真正缓存（null 无法区分
     *「没这个键」与「值为 null」），导致取不到图标的包（卸载/系统应用）每次 bind
     * 都走一遍 getApplicationIcon 的 IPC + 抛异常，是滑动掉帧大户。
     */
    private fun bindAppIcon(b: ItemNotificationBinding, pkg: String) {
        val ctx = b.root.context
        val icon: Drawable? = if (iconCache.containsKey(pkg)) {
            iconCache[pkg]
        } else {
            val d = try {
                ctx.packageManager.getApplicationIcon(pkg)
            } catch (e: Exception) {
                null
            }
            iconCache[pkg] = d
            d
        }
        if (icon != null) {
            b.ivAppIcon.setPadding(0, 0, 0, 0)
            b.ivAppIcon.imageTintList = null
            b.ivAppIcon.setImageDrawable(icon)
        } else {
            val p = (8 * ctx.resources.displayMetrics.density).toInt()
            b.ivAppIcon.setPadding(p, p, p, p)
            b.ivAppIcon.setImageResource(R.drawable.ic_bell)
            b.ivAppIcon.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(ctx, R.color.text_tertiary)
            )
        }
    }

    /**
     * 计算与当前列表的差异。纯计算、可在后台线程调用，配合 [applyDiff] 在主线程提交。
     * 日期头按 key（yyyy-MM-dd）识别、通知按 entity.id 识别。
     */
    fun computeDiff(grouped: List<TimelineItem>): DiffUtil.DiffResult {
        val old = items
        return DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = old.size
            override fun getNewListSize() = grouped.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean {
                val a = old[oldPos]
                val b = grouped[newPos]
                return when {
                    a is TimelineItem.Header && b is TimelineItem.Header -> a.key == b.key
                    a is TimelineItem.Entry && b is TimelineItem.Entry -> a.entity.id == b.entity.id
                    else -> false
                }
            }
            /** 只比影响渲染的字段 + 明文，跳过 Base64 密文大字符串比较 */
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean {
                val a = old[oldPos]
                val b = grouped[newPos]
                return when {
                    a is TimelineItem.Header && b is TimelineItem.Header -> a == b
                    a is TimelineItem.Entry && b is TimelineItem.Entry -> {
                        val x = a.entity
                        val y = b.entity
                        x.id == y.id && x.result == y.result && x.score == y.score &&
                            x.filterReason == y.filterReason && x.marked == y.marked &&
                            x.removedReason == y.removedReason && x.category == y.category &&
                            x.timestamp == y.timestamp && x.appName == y.appName &&
                            a.title == b.title && a.text == b.text
                    }
                    else -> false
                }
            }
        }, false) // 关闭 move 检测：历史按时间倒序，新通知只插头部，无需 O(N²) 的移动匹配
    }

    /** 主线程提交后台算好的差异结果 */
    fun applyDiff(grouped: List<TimelineItem>, diff: DiffUtil.DiffResult) {
        items = grouped
        diff.dispatchUpdatesTo(this)
    }
}
