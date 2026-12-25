package com.xiaodou.notify.engine

import android.content.Context
import com.xiaodou.notify.data.CryptoHelper
import com.xiaodou.notify.util.Prefs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v1.7.17 收纳盒：被「静默消除」的不重要通知不是消失，而是折叠进通知栏的一条汇总通知里。
 *
 * 设计要点（与静音铁律一致）：
 *  - 只记录「哪条通知被收起来了」这一元数据，用于展示；通知正文早已在别处加密落库；
 *  - v1.7.32：标题摘要改为 CryptoHelper 加密后落盘，与「通知内容加密」声称一致；
 *    兼容升级前已落盘的明文条目，读后下一次写自动转为密文；
 *  - 所有读写加 @Synchronized，避免并发通知回调丢更新；
 *  - 环形最多 20 条，存 Prefs，重启后汇总通知仍能恢复；
 *  - 绝不写 ringerMode / 音量，绝不动系统铃声。
 */
object FoldedNoticeStore {

    /** 一条收纳记录：时间 | 应用名 | 标题 | 原因 */
    data class Entry(val time: Long, val app: String, val title: String, val reason: String)

    private const val MAX = 20
    private const val SEP = "\u001f" // 单元分隔符，避免与用户文本里的逗号/竖线冲突

    @Volatile
    private var cache: List<Entry>? = null

    @Synchronized
    private fun load(ctx: Context): List<Entry> {
        cache?.let { return it }
        val raw = Prefs(ctx).foldedNotices
        val parsed = if (raw.isBlank()) emptyList() else raw.lines().mapNotNull { line ->
            val p = line.split(SEP, limit = 4)
            if (p.size == 4) {
                val t = p[0].toLongOrNull() ?: 0L
                // 兼容旧明文：解密失败/返回占位符时保留原字符串；新写入一律密文
                val dec = try { CryptoHelper.decrypt(p[2]) } catch (e: Exception) { "" }
                val title = if (dec.isBlank() || dec.startsWith("[内容已加密")) p[2] else dec
                Entry(t, p[1], title, p[3])
            } else null
        }
        cache = parsed
        return parsed
    }

    fun entries(ctx: Context): List<Entry> = load(ctx)

    /**
     * v1.7.21：按应用聚合。用户要的是「同一个应用的通知折叠成一组，点进去倒序看」，
     * 而不是把每条通知在通知栏里逐条罗列。每组按最新一条的时间倒序排列（最新应用在最上）。
     */
    data class AppGroup(val app: String, val entries: List<Entry>) {
        val count: Int get() = entries.size
        val latestTime: Long get() = entries.maxOf { it.time }
    }

    fun grouped(ctx: Context): List<AppGroup> =
        load(ctx).groupBy { it.app }
            .map { (app, list) -> AppGroup(app, list.sortedByDescending { it.time }) }
            .sortedByDescending { it.latestTime }

    private fun persist(ctx: Context, list: List<Entry>) {
        Prefs(ctx).foldedNotices = list.joinToString("\n") { e ->
            listOf(e.time.toString(), e.app, CryptoHelper.encrypt(e.title), e.reason).joinToString(SEP)
        }
    }

    /** 收纳一条通知，返回当前总数 */
    @Synchronized
    fun add(ctx: Context, app: String, title: String, reason: String): Int {
        val safeApp = app.replace(SEP, " ").replace('\n', ' ').take(40)
        val safeTitle = title.replace(SEP, " ").replace('\n', ' ').take(80)
        val safeReason = reason.replace(SEP, " ").replace('\n', ' ').take(40)
        val list = load(ctx).toMutableList()
        list.add(Entry(System.currentTimeMillis(), safeApp, safeTitle, safeReason))
        while (list.size > MAX) list.removeAt(0)
        cache = list
        persist(ctx, list)
        return list.size
    }

    /** v1.7.27：用户恢复/标为正常后，把对应条目从「保护中」收纳盒移除 */
    @Synchronized
    fun remove(ctx: Context, app: String, title: String): Boolean {
        val list = load(ctx).toMutableList()
        val key = title.replace(SEP, " ").replace('\n', ' ').take(20)
        val idx = list.indexOfFirst { e ->
            e.app == app && (e.title == title || key.isNotBlank() && e.title.startsWith(key))
        }
        if (idx < 0) return false
        list.removeAt(idx)
        cache = list
        persist(ctx, list)
        return true
    }

    @Synchronized
    fun clear(ctx: Context) {
        cache = emptyList()
        Prefs(ctx).foldedNotices = ""
    }

    /** 每次新建 SimpleDateFormat，避免共享实例在多线程下损坏 */
    fun formatTime(t: Long): String = try {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(t))
    } catch (e: Exception) { "" }
}
