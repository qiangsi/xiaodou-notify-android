package com.xiaodou.notify.listener

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.xiaodou.notify.XiaodouApp
import com.xiaodou.notify.engine.SnoozeScheduler
import kotlinx.coroutines.launch

/** v1.7.36：推迟提醒到点接收器（AlarmManager 拉起，不依赖进程存活） */
class SnoozeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra("id", -1L)
        if (id <= 0) return
        val app = context.applicationContext as? XiaodouApp ?: return
        val pending = goAsync()
        app.appScope.launch {
            try {
                SnoozeScheduler.fire(context.applicationContext, id)
            } finally {
                pending.finish()
            }
        }
    }
}
