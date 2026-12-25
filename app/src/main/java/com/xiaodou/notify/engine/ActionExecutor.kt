package com.xiaodou.notify.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import com.xiaodou.notify.XiaodouApp
import com.xiaodou.notify.data.Actions
import com.xiaodou.notify.data.NotificationEntity
import com.xiaodou.notify.data.Result
import com.xiaodou.notify.listener.NotificationBridge
import com.xiaodou.notify.util.DiagnosticProbe
import com.xiaodou.notify.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.TimeUnit

/** 规则动作执行结果 */
data class ActionOutcome(
    val applied: Boolean,
    val result: String,
    val reason: String
)

/**
 * 执行规则的各项动作。v1.7.35：所有动作都必须报告真实结果，不再「调用即成功」。
 * 系统受限动作明确降级说明，WEBHOOK 改后台异步、不阻塞过滤链、不谎称已转发。
 */
object ActionExecutor {

    private val handler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null

    fun execute(
        context: Context,
        entity: NotificationEntity,
        action: String,
        param: String,
        decryptedText: String,
        decryptedTitle: String
    ): ActionOutcome = when (action) {
        Actions.KEEP -> ActionOutcome(false, Result.KEPT, "规则保留")
        Actions.DISMISS -> {
            // cancelNotification 需要系统 StatusBarNotification.key，不能用数据库 id
            val key = entity.sysKey
            if (key.isNullOrEmpty()) {
                ActionOutcome(false, Result.KEPT, "无法消除：缺少系统通知标识（旧版本记录）")
            } else {
                val removed = NotificationBridge.cancel(key)
                if (!removed) {
                    DiagnosticProbe.onDismissFail("规则拦截:${entity.packageName}")
                    ActionOutcome(false, Result.KEPT, "消除失败：系统未移除该通知，已保留")
                } else {
                    foldIntoSummary(context, entity, decryptedTitle, "规则拦截")
                    ActionOutcome(true, Result.RULE, "已收纳")
                }
            }
        }
        Actions.MUTE -> {
            // 静音 = 静默消除这一条通知，绝不改系统铃声
            val key = entity.sysKey
            if (key.isNullOrEmpty()) {
                ActionOutcome(false, Result.KEPT, "无法静默消除：缺少系统通知标识（旧版本记录）")
            } else {
                val removed = NotificationBridge.cancel(key)
                if (!removed) {
                    DiagnosticProbe.onDismissFail("规则静默:${entity.packageName}")
                    ActionOutcome(false, Result.KEPT, "消除失败：系统未移除该通知，已保留")
                } else {
                    foldIntoSummary(context, entity, decryptedTitle, "规则静默")
                    ActionOutcome(true, Result.RULE, "已静默收纳")
                }
            }
        }
        Actions.SNOOZE -> {
            // v1.7.35：推迟必须先真正消除原通知并实查，失败不报「已推迟」
            val key = entity.sysKey
            if (key.isNullOrEmpty()) {
                ActionOutcome(false, Result.KEPT, "推迟失败：缺少系统通知标识（旧版本记录）")
            } else if (!NotificationBridge.cancel(key)) {
                DiagnosticProbe.onDismissFail("规则推迟:${entity.packageName}")
                ActionOutcome(false, Result.KEPT, "推迟失败：系统未移除原通知，已保留")
            } else {
                foldIntoSummary(context, entity, decryptedTitle, "规则推迟")
                snooze(context, entity, param, decryptedTitle, decryptedText)
                ActionOutcome(true, Result.RULE, "已推迟并加入待办")
            }
        }
        // 系统不允许第三方 App 改写他人通知内容/提示音，诚实降级不伪装成功
        Actions.REPLACE -> ActionOutcome(false, Result.KEPT, "替换内容受系统限制未执行；可在历史中查看原文")
        Actions.RINGTONE -> ActionOutcome(false, Result.KEPT, "更改铃声受系统限制未执行")
        Actions.TTS -> {
            val ok = speak(context, decryptedTitle, decryptedText)
            ActionOutcome(ok, Result.KEPT, if (ok) "已提交朗读（TTS 初始化异步）" else "朗读未启动")
        }
        Actions.CALL_UI -> {
            val ok = NotificationBridge.showCallStyle(context, decryptedTitle, decryptedText)
            ActionOutcome(ok, Result.KEPT, if (ok) "来电式提醒已发出" else "来电式提醒未发出")
        }
        Actions.TAP_BUTTON -> ActionOutcome(false, Result.KEPT, "点击按钮需系统辅助权限，未启用")
        Actions.OPEN -> {
            val ok = NotificationBridge.openNotification(context, entity.packageName)
            ActionOutcome(ok, Result.KEPT, if (ok) "已打开通知" else "打开失败：无可用启动入口")
        }
        Actions.WEBHOOK -> {
            // v1.7.35：不再同步阻塞过滤链（最坏 31 秒），也不谎称「已转发」
            val scope = (context.applicationContext as? XiaodouApp)?.appScope
            if (scope == null || param.isBlank()) {
                ActionOutcome(false, Result.KEPT, "转发未执行：无可用协程作用域或未配置 URL")
            } else {
                scope.launch(Dispatchers.IO) {
                    val ok = WebhookSender.send(param, decryptedTitle, decryptedText, entity)
                    if (!ok) DiagnosticProbe.onBackgroundError("Webhook 转发失败：$param")
                }
                ActionOutcome(false, Result.KEPT, "转发已提交后台（结果见诊断）")
            }
        }
        else -> ActionOutcome(false, Result.KEPT, "未知动作")
    }

    /** v1.7.17：规则消除后把这条通知收进「保护中」汇总，失败不影响主流程。 */
    private fun foldIntoSummary(context: Context, entity: NotificationEntity, title: String, reason: String) {
        try {
            FoldedNoticeStore.add(context, entity.appName, title, reason)
            NotificationBridge.showFolded(context)
        } catch (e: Exception) { }
    }

    private fun snooze(context: Context, entity: NotificationEntity, param: String, title: String, text: String) {
        val minutes = param.toIntOrNull()?.coerceIn(1, 1440) ?: 10
        (context.applicationContext as? XiaodouApp)?.prefs?.addTodo(entity.id)
        handler.postDelayed({
            NotificationBridge.showSnoozed(context, entity.id, title, text)
        }, TimeUnit.MINUTES.toMillis(minutes.toLong()))
    }

    /** 返回是否成功提交朗读；TTS 初始化是异步的，措辞不声称「已朗读完成」 */
    private fun speak(context: Context, title: String, text: String): Boolean {
        return try {
            if (tts == null) {
                tts = TextToSpeech(context) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        tts?.setLanguage(Locale.CHINA)
                        tts?.speak("$title，$text", TextToSpeech.QUEUE_FLUSH, null, "xiaodou-tts")
                    }
                }
            } else {
                tts?.speak("$title，$text", TextToSpeech.QUEUE_FLUSH, null, "xiaodou-tts")
            }
            true
        } catch (e: Exception) { false }
    }

    /** 智能静音判定：短时间内同 App 高频通知时，静默消除该条（阈值/窗口可配 FR-E2） */
    fun shouldSmartMute(context: Context, pkg: String, category: String?, prefs: Prefs): Boolean =
        MuteController.shouldSmartMute(context, pkg, category, prefs)

    /** 兼容旧调用：只清空高频判定窗口，不影响系统铃声 */
    fun unmute(context: Context, prefs: Prefs) = MuteController.clearWindows()
}
