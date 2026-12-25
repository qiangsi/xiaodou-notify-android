package com.xiaodou.notify.listener

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder

/** 前台保活服务：降低被系统杀后台的概率（PRD 非功能需求）。 */
class KeepAliveService : Service() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // v1.7.32：监听权限被撤销时不再常驻守护通知，避免空占通知栏
        if (!com.xiaodou.notify.util.isListenerEnabled(this)) {
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (e: Exception) { }
            try { stopSelf() } catch (e: Exception) { }
            return START_NOT_STICKY
        }
        // v1.7.17：守护通知统一由 NotificationBridge 构建，收纳的不重要通知折叠进同一条
        try {
            startForeground(GUARD_ID, NotificationBridge.guardNotification(this))
        } catch (e: Exception) {
            // Android 12+ 后台启动限制或渠道异常：交给看门狗下一周期，绝不崩进程
            com.xiaodou.notify.util.DiagnosticProbe.onBackgroundError("startForeground: ${e.javaClass.simpleName}")
            try { stopSelf() } catch (ignored: Exception) { }
            return START_STICKY
        }
        KeepAliveJobService.schedule(applicationContext)
        return START_STICKY
    }

    /** 从最近任务划掉时立即安排看门狗恢复 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        KeepAliveJobService.schedule(applicationContext)
        try {
            start(applicationContext)
        } catch (e: Exception) {
            // Android 12+ 可能禁止后台启动前台服务，交给看门狗下一周期处理
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        KeepAliveJobService.schedule(applicationContext)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val GUARD_ID = 1001

        fun start(context: Context) {
            try {
                val i = Intent(context, KeepAliveService::class.java)
                context.startForegroundService(i)
            } catch (e: Exception) {
                // 后台启动限制：绝不向上抛异常崩进程，交给看门狗下个周期
                com.xiaodou.notify.util.DiagnosticProbe.onBackgroundError("KeepAliveService.start: ${e.javaClass.simpleName}")
            }
        }
    }
}
