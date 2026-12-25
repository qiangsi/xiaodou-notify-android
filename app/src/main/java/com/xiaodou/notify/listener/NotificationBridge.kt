package com.xiaodou.notify.listener

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.toBitmap
import com.xiaodou.notify.XiaodouApp
import com.xiaodou.notify.R
import com.xiaodou.notify.engine.FoldedNoticeStore
import com.xiaodou.notify.ui.MainActivity

/**
 * 通知操作桥接：恢复、推迟、来电式提醒、打开通知、撤销。
 * cancel() 由 NotificationListenerService 实现。
 */
object NotificationBridge {

    private fun nm(context: Context) = context.getSystemService(NotificationManager::class.java)

    /**
     * 通过监听器用系统 key 精确消除通知，并用 activeNotifications 实查确认消失。
     * v1.7.32：不再「调用没抛异常就算成功」，杜绝假成功。
     */
    fun cancel(key: String): Boolean {
        val service = NotificationMonitorService.instance ?: return false
        if (key.isBlank()) return false
        try {
            service.cancelNotification(key)
        } catch (e: Exception) {
            return false
        }
        return waitUntilGone(key, null, -1, null)
    }

    /**
     * v1.7.36：取消前复核通知栏里同 key 的活动通知是否仍是本次评估的同一条
     * （postTime 与标题/正文一致）。已被 App 更新成新版本时返回 false，绝不误删新通知；
     * 通知已不在栏里则走 cancel() 的实查逻辑。
     */
    fun cancelVerified(key: String, postTime: Long, title: String, text: String): Boolean {
        val current = try {
            NotificationMonitorService.instance?.activeNotifications?.firstOrNull { it.key == key }
        } catch (e: Exception) { null }
        if (current != null) {
            val (curTitle, curText) = NotificationMonitorService.titleTextOf(current)
            if (current.postTime != postTime || curTitle != title || curText != text) return false
        }
        return cancel(key)
    }

    /** 双路消除（key + package/tag/id），适配三星/Android 17 会话与分组通知；实查确认 */
    fun cancelSbn(
        key: String, pkg: String, id: Int, tag: String?
    ): Boolean {
        val service = NotificationMonitorService.instance ?: return false
        try {
            if (key.isNotBlank()) service.cancelNotification(key)
        } catch (e: Exception) { }
        try {
            service.cancelNotification(pkg, tag, id)
        } catch (e: Exception) { }
        return waitUntilGone(key, pkg, id, tag)
    }

    /**
     * 短重试 4 次实查是否真的从通知栏消失。
     * v1.7.33：读不到 activeNotifications（instance 为空、抛异常、返回 null）一律视为
     * 「无法确认」，返回 false，绝不当成消除成功写「已收纳」。
     */
    private fun waitUntilGone(
        key: String, pkg: String?, id: Int, tag: String?
    ): Boolean {
        for (attempt in 0..3) {
            val service = NotificationMonitorService.instance ?: return false
            val active = try { service.activeNotifications } catch (e: Exception) { return false }
                ?: return false
            val stillPosted = active.any { sbn ->
                (key.isNotBlank() && sbn.key == key) ||
                    (pkg != null && sbn.packageName == pkg && sbn.id == id && sbn.tag == tag)
            }
            if (!stillPosted) return true
            if (attempt < 3) Thread.sleep(60)
        }
        return false
    }

    data class RestoreResult(
        val visible: Boolean,
        val hasOriginalIntent: Boolean,
        val channel: String,
        val detail: String
    )

    /**
     * FR-H4 / v1.7.29：把历史通知重新发布到通知栏。
     *
     * v1.7.28 仍被用户反馈「提示已恢复，但通知栏里没有 / 点进去还是小豆」，逐一修掉四个真实成因：
     *  1) 旧版 setWhen(原通知时间) 会把恢复出来的通知按几小时/几天前的旧时间排在通知栏最底部，
     *     甚至被系统折叠进旧分组，用户下拉看不到 → 改为当前时间，必定出现在最新位置；
     *  2) RestoredIntentStore 改为加密持久化，重启后仍能绑定原 contentIntent，点击直达原目标；
     *  3) 若「恢复的通知」渠道被用户关掉（IMPORTANCE_NONE），notify 会静默失败 → 自动退到
     *     CH_SNOOZED 渠道，保证恢复可见；
     *  4) 先检查原通知是否其实还在通知栏（cancel 失败的情况），在则不重复发；
     *  5) 用 activeNotifications 校验是否真的发出，返回真实结果，杜绝「假成功」Toast。
     */
    fun showRestored(
        context: Context, id: Long, title: String, text: String,
        appName: String, packageName: String = "", timestamp: Long = 0L,
        sysKey: String? = ""
    ): RestoreResult {
        // 原通知仍在通知栏（消除失败等）：无需重发，直接视为已恢复
        if (!sysKey.isNullOrBlank()) {
            val stillPosted = try {
                NotificationMonitorService.instance?.activeNotifications?.any { it.key == sysKey } == true
            } catch (e: Exception) { false }
            if (stillPosted) {
                // v1.7.34：只探查不消费，否则真正的恢复会退化成打开 App 首页
                val hasIntent = com.xiaodou.notify.util.RestoredIntentStore.peek(sysKey)
                com.xiaodou.notify.util.DiagnosticProbe.onRestore(packageName, hasIntent, true, "already_in_bar")
                return RestoreResult(true, hasIntent, "already_in_bar", "原通知仍在通知栏")
            }
        }

        val originalPi = com.xiaodou.notify.util.RestoredIntentStore.get(sysKey)
        val openPi: PendingIntent = originalPi ?: run {
            val launch: Intent? = if (packageName.isNotBlank()) {
                try {
                    context.packageManager.getLaunchIntentForPackage(packageName)?.addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    )
                } catch (e: Exception) { null }
            } else null
            val openIntent = launch ?: Intent(context, MainActivity::class.java).putExtra("open_history", true)
            PendingIntent.getActivity(
                context, id.toInt(), openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val channel = restoredChannel(context)
        val largeIcon: Bitmap? = try {
            if (packageName.isNotBlank()) {
                context.packageManager.getApplicationIcon(packageName).toBitmap(96, 96)
            } else null
        } catch (e: Exception) { null }

        // 锁屏不泄露通知正文：公开版本只显示应用名与「已恢复通知」占位（P1 安全）
        val publicVersion = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle(appName)
            .setContentText(context.getString(R.string.restored_lock_screen_hint))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSubText("已恢复 · $appName")
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        if (largeIcon != null) builder.setLargeIcon(largeIcon)

        val notifyId = "restored_$id".hashCode()
        var visible = false
        var detail = "blocked"
        try {
            val manager = nm(context) ?: return RestoreResult(false, originalPi != null, channel, "no_manager")
            manager.notify(notifyId, builder.build())
            // 只认 activeNotifications 实查（删掉「渠道开着即视为成功」的假成功兜底）
            for (attempt in 0..2) {
                visible = manager.activeNotifications.any { it.id == notifyId }
                if (visible) { detail = "ok"; break }
                if (attempt < 2) Thread.sleep(40)
            }
        } catch (e: Exception) {
            com.xiaodou.notify.util.DiagnosticProbe.onRestore(packageName, originalPi != null, false, "err:${e.javaClass.simpleName}")
            return RestoreResult(false, originalPi != null, channel, e.javaClass.simpleName)
        }
        com.xiaodou.notify.util.DiagnosticProbe.onRestore(
            packageName, originalPi != null, visible, "$detail/$channel"
        )
        return RestoreResult(visible, originalPi != null, channel, if (visible) "ok" else "channel_blocked")
    }

    /** 渠道不存在则创建；被用户手动关闭则退回始终可用的 CH_SNOOZED，保证恢复一定看得见 */
    private fun restoredChannel(context: Context): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return XiaodouApp.CH_RESTORED
        val manager = nm(context) ?: return XiaodouApp.CH_RESTORED
        val ch = try { manager.getNotificationChannel(XiaodouApp.CH_RESTORED) } catch (e: Exception) { null }
        if (ch == null) {
            try {
                manager.createNotificationChannel(
                    NotificationChannel(
                        XiaodouApp.CH_RESTORED,
                        context.getString(R.string.channel_restored),
                        NotificationManager.IMPORTANCE_HIGH
                    )
                )
            } catch (e: Exception) { }
            return XiaodouApp.CH_RESTORED
        }
        return if (ch.importance == NotificationManager.IMPORTANCE_NONE) XiaodouApp.CH_SNOOZED
        else XiaodouApp.CH_RESTORED
    }

    private fun channelIsEnabled(context: Context, channel: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        return try {
            val ch = nm(context)?.getNotificationChannel(channel) ?: return false
            ch.importance != NotificationManager.IMPORTANCE_NONE
        } catch (e: Exception) { false }
    }

    /**
     * v1.7.17「保护中」守护通知：保活服务与收纳汇总共用同一条（id=1001），
     * 避免通知栏出现两条常驻。无收纳时显示普通守护文案；有收纳时【下拉展开】即可看到
     * 被折叠的不重要通知列表（InboxStyle 逐条展示时间 + 应用 + 标题）。
     *
     * 关键：用 CH_GUARD（IMPORTANCE_LOW）——静默不响铃不振动，但【可展开】。
     * 之前用 IMPORTANCE_MIN 会让通知在通知栏收起、看不到 InboxStyle 详情，等于没折叠。
     * setOngoing 只阻止侧滑清除，不影响下拉展开。内容已在别处加密落库，此处仅摘要。
     * 本方法绝不写系统铃声。
     */
    fun guardNotification(context: Context): Notification {
        val entries = FoldedNoticeStore.entries(context)
        val groups = FoldedNoticeStore.grouped(context)
        // v1.7.24：点「保护中」通知不再弹出独立新页面，直接进主界面历史页（倒序查看全部通知）。
        val openPi = PendingIntent.getActivity(
            context, GUARD_NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).putExtra("open_history", true),
            piFlagsCompat()
        )
        val builder = NotificationCompat.Builder(context, XiaodouApp.CH_GUARD)
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle(context.getString(R.string.folded_title))
            .setContentText(
                if (entries.isEmpty()) context.getString(R.string.keep_alive_text)
                else context.getString(R.string.folded_group_summary, entries.size, groups.size)
            )
            .setContentIntent(openPi)
            .setOngoing(true)
            .setShowWhen(false)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (groups.isNotEmpty()) {
            // v1.7.21：按应用折叠——同一应用只占一行「应用 · N 条」，不再逐条罗列。
            // v1.7.24：点开通知直接进主界面历史页（倒序查看全部），不再弹出独立页面。
            val inbox = NotificationCompat.InboxStyle()
            groups.take(8).forEach { g ->
                inbox.addLine(context.getString(R.string.folded_group_header, g.app, g.count))
            }
            inbox.setSummaryText(context.getString(R.string.folded_text, entries.size))
            builder.setStyle(inbox)
        }
        return builder.build()
    }

    /** 收纳一条通知后刷新守护通知（仍是同一条 id=1001） */
    fun showFolded(context: Context) {
        nm(context).notify(GUARD_NOTIFICATION_ID, guardNotification(context))
    }

    fun clearFolded(context: Context) {
        FoldedNoticeStore.clear(context)
        showFolded(context)
    }

    private fun piFlagsCompat(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        else PendingIntent.FLAG_UPDATE_CURRENT

    /** 5 秒撤销按钮（FR-E1） */
    fun showUndo(context: Context, id: Long, title: String) {
        val undoPi = PendingIntent.getBroadcast(
            context, id.toInt(),
            Intent(context, UndoReceiver::class.java).putExtra("id", id).putExtra("title", title),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(context, XiaodouApp.CH_RESTORED)
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle(context.getString(R.string.undo_notification_title))
            .setContentText(title)
            .addAction(R.drawable.ic_history, context.getString(R.string.undo_action), undoPi)
            .setTimeoutAfter(5000)
            .setAutoCancel(true)
            .build()
        nm(context).notify("undo_$id".hashCode(), n)
    }

    /** FR-E3：验证码一键复制通知（系统不允许给他人通知加按钮时的降级方案） */
    fun showCodeCopy(context: Context, id: Long, code: String) {
        val copyPi = PendingIntent.getBroadcast(
            context, ("code_$id").hashCode(),
            Intent(context, CodeCopyReceiver::class.java).putExtra("code", code),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(context, XiaodouApp.CH_SNOOZED)
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle(context.getString(R.string.code_detected_title))
            .setContentText(context.getString(R.string.code_detected_text, code))
            .addAction(R.drawable.ic_history, context.getString(R.string.code_copy_action), copyPi)
            .setContentIntent(copyPi)
            .setAutoCancel(true)
            .setTimeoutAfter(60_000)
            .build()
        nm(context).notify(("code_$id").hashCode(), n)
    }

    fun showSnoozed(context: Context, id: Long, title: String, text: String) {
        val n = NotificationCompat.Builder(context, XiaodouApp.CH_SNOOZED)
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .build()
        nm(context).notify("snoozed_$id".hashCode(), n)
    }

    /** 来电式强提醒（FR-R3-7）：全屏 + 持续响铃，尽力而为 */
    fun showCallStyle(context: Context, title: String, text: String): Boolean {
        return try {
        val fullScreenPi = PendingIntent.getActivity(
            context, 99,
            Intent(context, MainActivity::class.java).putExtra("call_ui", true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(context, XiaodouApp.CH_CALL_UI)
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(fullScreenPi)
            .setFullScreenIntent(fullScreenPi, true)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .build()
        nm(context).notify("call_ui".hashCode(), n)
        true
        } catch (e: Exception) { false }
    }

    fun openNotification(context: Context, packageName: String): Boolean {
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (e: Exception) { false }
    }

    private const val GUARD_NOTIFICATION_ID = 1001
}
