package com.xiaodou.notify.engine

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.xiaodou.notify.XiaodouApp
import com.xiaodou.notify.data.CryptoHelper
import com.xiaodou.notify.listener.NotificationBridge
import com.xiaodou.notify.listener.SnoozeReceiver
import com.xiaodou.notify.util.DiagnosticProbe

/**
 * v1.7.36：推迟提醒持久化 + AlarmManager 调度。
 *
 * 旧实现只用 Handler.postDelayed，进程一被杀提醒就永远丢失；现在待办条目写入
 * SharedPreferences，并用 AlarmManager 到点拉起 [SnoozeReceiver]；开机/应用启动时
 * 按持久化条目重新下发。调度失败写诊断并留日志，不静默吞掉。
 */
object SnoozeScheduler {

    private const val SP_NAME = "xiaodou_snooze"
    private const val KEY_PENDING = "pending"
    private const val ACTION_SNOOZE = "com.xiaodou.notify.action.SNOOZE"
    private const val EXTRA_ID = "id"

    private fun sp(context: Context) =
        context.applicationContext.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)

    fun pendingRaw(context: Context): String = sp(context).getString(KEY_PENDING, "") ?: ""

    fun pending(context: Context): List<SnoozePlan.Entry> = SnoozePlan.parse(pendingRaw(context))

    /**
     * 登记一条推迟提醒并下发系统闹钟；返回 dueAt。
     * v1.7.37：改用同步 commit() 落盘——apply() 是异步写，登记后进程立刻被杀条目可能没写进去，
     * 闹钟到点查不到条目，提醒就丢了。落盘失败写诊断与日志，不静默。
     */
    fun schedule(context: Context, id: Long, minutes: Int): Long {
        val dueAt = System.currentTimeMillis() + minutes * 60_000L
        val raw = SnoozePlan.upsert(pendingRaw(context), id, dueAt)
        if (!sp(context).edit().putString(KEY_PENDING, raw).commit()) {
            DiagnosticProbe.onBackgroundError("推迟提醒登记落盘失败 id=$id")
            android.util.Log.w("XiaodouSnooze", "snooze commit failed id=$id")
        }
        setAlarm(context, id, dueAt)
        return dueAt
    }

    /** 进程重启/开机后按持久化条目重新下发闹钟（已过期的立即触发） */
    fun rescheduleAll(context: Context) {
        pending(context).forEach { setAlarm(context, it.id, it.dueAt) }
    }

    private fun alarmIntent(context: Context, id: Long): PendingIntent {
        val intent = Intent(context.applicationContext, SnoozeReceiver::class.java).apply {
            action = ACTION_SNOOZE
            putExtra(EXTRA_ID, id)
        }
        return PendingIntent.getBroadcast(
            context.applicationContext,
            SnoozePlan.requestCode(id),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun setAlarm(context: Context, id: Long, dueAt: Long) {
        try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            if (am == null) {
                DiagnosticProbe.onBackgroundError("推迟提醒调度失败：AlarmManager 不可用 id=$id")
                return
            }
            val pi = alarmIntent(context, id)
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            if (canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, dueAt, pi)
            } else {
                // 没有精确闹钟权限时用非精确 idle 闹钟：仍会送达，只是可能延迟几分钟
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, dueAt, pi)
            }
        } catch (e: Exception) {
            DiagnosticProbe.onBackgroundError("推迟提醒调度失败(${e.javaClass.simpleName}) id=$id")
            android.util.Log.w("XiaodouSnooze", "setAlarm failed id=$id: ${e.javaClass.simpleName}")
        }
    }

    /** 到点触发：按 id 取回原通知（密文存库），发布推迟提醒；条目只消费一次 */
    suspend fun fire(context: Context, id: Long) {
        val raw = pendingRaw(context)
        val entry = SnoozePlan.find(raw, id)
        sp(context).edit().putString(KEY_PENDING, SnoozePlan.remove(raw, id)).commit()
        if (entry == null) {
            // v1.7.37：闹钟响了却查不到登记条目（已消费/登记未落盘），写诊断，不静默返回
            DiagnosticProbe.onBackgroundError("推迟提醒触发时未找到登记条目 id=$id")
            return
        }
        val app = context.applicationContext as? XiaodouApp ?: return
        try {
            val entity = app.database.notificationDao().getById(id)
            if (entity == null) {
                DiagnosticProbe.onBackgroundError("推迟提醒失败：原通知记录已不存在 id=$id")
                return
            }
            val title = CryptoHelper.decrypt(entity.titleEnc)
            val text = CryptoHelper.decrypt(entity.textEnc)
            NotificationBridge.showSnoozed(context.applicationContext, id, title, text)
        } catch (e: Exception) {
            DiagnosticProbe.onBackgroundError("推迟提醒失败：${e.javaClass.simpleName}")
        }
    }
}
