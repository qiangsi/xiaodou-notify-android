package com.xiaodou.notify.listener

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.xiaodou.notify.data.CryptoHelper
import com.xiaodou.notify.data.Result
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** 5 秒撤销按钮点击接收器 */
class UndoReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra("id", -1L)
        if (id < 0) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val app = context.applicationContext as com.xiaodou.notify.XiaodouApp
                val entity = app.database.notificationDao().getById(id)
                if (entity != null) {
                    val title = CryptoHelper.decrypt(entity.titleEnc)
                    // v1.7.32：只有实查确认恢复成功才改库与移出收纳盒，杜绝假成功
                    val outcome = NotificationBridge.showRestored(
                        context, entity.id,
                        title,
                        CryptoHelper.decrypt(entity.textEnc),
                        entity.appName,
                        entity.packageName,
                        entity.timestamp,
                        entity.sysKey
                    )
                    if (outcome.visible) {
                        val removed = com.xiaodou.notify.engine.FoldedNoticeStore.remove(context, entity.appName, title)
                        if (removed) NotificationBridge.showFolded(context)
                        app.database.notificationDao().update(entity.copy(result = Result.KEPT, filterReason = "用户撤销恢复"))
                    } else {
                        com.xiaodou.notify.util.DiagnosticProbe.onRestore(
                            entity.packageName, outcome.hasOriginalIntent, false, "undo_failed"
                        )
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}
