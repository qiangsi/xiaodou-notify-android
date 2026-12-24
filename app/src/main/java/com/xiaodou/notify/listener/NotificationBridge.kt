package com.xiaodou.notify.listener

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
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

    /** 通过监听器用系统 key 精确消除通知 */
    fun cancel(key: String): Boolean {
        val service = NotificationMonitorService.instance ?: return false
        return try {
            service.cancelNotification(key)
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * FR-H4 / v1.7.28：把历史通知重新发布到通知栏。
     * 旧实现点击只跳小豆历史页（或原 App 启动页），「内容下载管理器」这类系统 App 没有启动页，
     * 用户点进去仍是小豆历史页，感知为「只响了一声、没恢复」。
     * 现在优先绑定拦截时保存的原通知 contentIntent，点开直达原通知的目标（如 APK 安装页）；
     * 仅当原 Intent 不可用（如 App 重启前未记录）才降级到原 App 启动页 / 小豆历史页。
     */
    fun showRestored(
        context: Context, id: Long, title: String, text: String,
        appName: String, packageName: String = "", timestamp: Long = 0L,
        sysKey: String? = ""
    ) {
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
        val n = NotificationCompat.Builder(context, XiaodouApp.CH_RESTORED)
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSubText("已恢复 · $appName")
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .setWhen(if (timestamp > 0) timestamp else System.currentTimeMillis())
            .setShowWhen(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        nm(context).notify("restored_$id".hashCode(), n)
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
    fun showCallStyle(context: Context, title: String, text: String) {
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
    }

    fun openNotification(context: Context, packageName: String) {
        try {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (e: Exception) { }
    }

    private const val GUARD_NOTIFICATION_ID = 1001
}
