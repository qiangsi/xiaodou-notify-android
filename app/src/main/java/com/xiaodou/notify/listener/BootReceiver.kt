package com.xiaodou.notify.listener

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.xiaodou.notify.util.isListenerEnabled

/** 开机/升级后恢复前台服务；通知监听权限仍需在系统设置中开启。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        KeepAliveJobService.schedule(context.applicationContext)
        // v1.7.36：开机后重新下发持久化的推迟提醒闹钟
        try {
            com.xiaodou.notify.engine.SnoozeScheduler.rescheduleAll(context.applicationContext)
        } catch (e: Exception) {
            com.xiaodou.notify.util.DiagnosticProbe.onBackgroundError("开机恢复推迟提醒失败：${e.javaClass.simpleName}")
        }
        if (isListenerEnabled(context)) {
            KeepAliveService.start(context.applicationContext)
        }
    }
}
