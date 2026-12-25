package com.xiaodou.notify.listener

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.xiaodou.notify.XiaodouApp
import com.xiaodou.notify.R
import com.xiaodou.notify.data.Actions
import com.xiaodou.notify.data.CryptoHelper
import com.xiaodou.notify.data.FilterRule
import com.xiaodou.notify.data.NotificationEntity
import com.xiaodou.notify.data.Result
import com.xiaodou.notify.engine.ActionExecutor
import com.xiaodou.notify.engine.DedupePolicy
import com.xiaodou.notify.engine.FeedbackNoticeFilter
import com.xiaodou.notify.engine.LearnPolicy
import com.xiaodou.notify.engine.FoldedNoticeStore
import com.xiaodou.notify.engine.MatchContext
import com.xiaodou.notify.engine.NoticePolicy
import com.xiaodou.notify.engine.PipelinePolicy
import com.xiaodou.notify.engine.RuleEngine
import com.xiaodou.notify.engine.SpamScorer
import com.xiaodou.notify.util.DiagnosticProbe
import com.xiaodou.notify.util.ProHelper
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 通知监听服务：产品技术底座。
 * onNotificationPosted → 加密落库 → 排除判定 → 规则匹配 → AI 打分 → 执行动作。
 */
class NotificationMonitorService : NotificationListenerService() {

    companion object {
        private const val TAG = "XiaodouDiag"

        @Volatile
        var instance: NotificationMonitorService? = null
            private set

        /**
         * 真正的连接状态：只有系统回调 onListenerConnected 才为 true。
         * 注意：不能用 instance != null 判断！服务 onCreate 只代表进程内创建了实例，
         * 并不代表系统真正绑定了 listener。国产 ROM 上常见「实例存在但从未连接」的假连接，
         * 这正是「权限已给、进程也在、但收不到任何通知」的根因。
         */
        @Volatile
        var connected: Boolean = false
            private set

        /** 监听服务是否真正连接到系统（以 onListenerConnected 为准）。 */
        val isConnected: Boolean get() = connected

        /**
         * v1.7.35：per-key 串行锁（striped Mutex，固定 32 槽，不会随通知数量增长）。
         * 同一 sbn.key 的落库/更新/消除必须串行，避免同 key 更新互相覆盖；不同 key 仍并行。
         */
        private val KEY_LOCKS = Array(32) { Mutex() }

        /**
         * 读取系统当前实际允许本监听器接收的通知类型（API 33+）。
         * v1.4.3 诊断用：若返回空，说明系统把本监听器允许的类型判为空 —— 一条通知都分发不过来。
         * 这是 v1.4.2 之前 Manifest 写错 default_filter_types（逗号+非法值）留下的后遗症，
         * 需要撤销并重新授予通知使用权让系统重新读取。
         */
        fun allowedTypesText(): String {
            val s = instance ?: return "未知（服务未连接）"
            // 1) 反射尝试不同 API 级别上的方法名（部分 ROM 上不存在或签名不同）
            for (mn in arrayOf("getAllowedNotificationTypes", "getNotificationTypes")) {
                try {
                    val m = s.javaClass.getMethod(mn)
                    val arr = m.invoke(s) as? IntArray
                    if (arr != null) {
                        if (arr.isEmpty()) {
                            return "空 ← 系统不允许任何类型（需卸载重装让系统重读配置）"
                        }
                        // 位标志：conversations=1, alerting=2, silent=4, ongoing=8
                        val parts = mutableListOf<String>()
                        if (arr.any { (it and 1) != 0 }) parts += "conversations"
                        if (arr.any { (it and 2) != 0 }) parts += "alerting"
                        if (arr.any { (it and 4) != 0 }) parts += "silent"
                        if (arr.any { (it and 8) != 0 }) parts += "ongoing"
                        return parts.joinToString("|").ifBlank { "未识别：${arr.joinToString(",")}" }
                    }
                } catch (e: Exception) { }
            }
            // 2) 系统接口读不到时，回退读 APK 声明值 + 当前可见通知数，避免误报「均正常」
            val declared = try {
                val ai = s.packageManager.getServiceInfo(
                    ComponentName(s, NotificationMonitorService::class.java), 0
                )
                ai.metaData?.getString("android.service.notification.default_filter_types") ?: "(未声明)"
            } catch (e: Exception) { "(读取失败)" }
            val active = try { s.activeNotifications?.size ?: -1 } catch (e: Exception) { -1 }
            return "系统接口不可读；本版声明=$declared；当前可见通知=$active 条"
        }

        /**
         * 请求系统重新绑定监听服务。
         * 关键修复：过去用 instance != null 判断，导致「假连接」时永远跳过重绑。
         * 现在只要未真正 connected 就主动 rebind。
         */
        fun rebindIfNeeded(context: Context) {
            if (connected) return
            try {
                val cn = ComponentName(context.applicationContext, NotificationMonitorService::class.java)
                requestRebind(cn)
                android.util.Log.d(TAG, "rebindIfNeeded: requestRebind (connected=$connected)")
            } catch (e: Exception) {
                android.util.Log.w(TAG, "rebindIfNeeded failed: ${e.javaClass.simpleName}")
            }
        }

        /**
         * 强制重连（诊断页/看门狗用）：requestRebind 在部分 ROM 上对「假连接」无效，
         * 通过 disable→enable 组件强制系统重新走一遍绑定流程。这是国产 ROM 上最有效的手段。
         */
        /**
         * v1.7.33：manual=true 为用户在诊断页手动点击，跳过自动限频与失败封禁并重置计数，
         * 否则连续失败 3 次会永久锁死、连手动入口也被挡。
         */
        fun forceRebind(context: Context, manual: Boolean = false): Boolean {
            val app = context.applicationContext as? XiaodouApp ?: return false
            val prefs = app.prefs
            val now = System.currentTimeMillis()
            if (!manual) {
                if (prefs.forceRebindFailCount >= 3) {
                    DiagnosticProbe.onRebindSkipped("连续失败 ${prefs.forceRebindFailCount} 次，自动重绑暂停（可在诊断页手动重绑）")
                    return false
                }
                if (now - prefs.lastForceRebindAt < 3_600_000L) return false
            } else {
                prefs.forceRebindFailCount = 0
                DiagnosticProbe.onRebindSkipped("手动重绑：已覆盖自动限频与失败封禁")
            }
            prefs.lastForceRebindAt = now
            if (!manual) prefs.forceRebindFailCount += 1
            val cn = ComponentName(context.applicationContext, NotificationMonitorService::class.java)
            return try {
                val pm = context.applicationContext.packageManager
                val flags = android.content.pm.PackageManager.DONT_KILL_APP
                // 两步都带 DONT_KILL_APP：避免切换瞬间进程被杀；disabled 是持久状态，只能靠本次 enable 恢复
                pm.setComponentEnabledSetting(
                    cn, android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED, flags
                )
                pm.setComponentEnabledSetting(
                    cn, android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED, flags
                )
                android.util.Log.d(TAG, "forceRebind: component toggled safely (fail=${prefs.forceRebindFailCount})")
                true
            } catch (e: Exception) {
                android.util.Log.w(TAG, "forceRebind toggle failed: ${e.javaClass.simpleName}")
                DiagnosticProbe.onRebindSkipped("toggle 异常: ${e.javaClass.simpleName}")
                rebindIfNeeded(context)
                false
            }
        }

        /** 验证码识别正则：4~8 位数字/大写字母，独立成词 */
        private val CODE_PATTERN = Regex("(?<![A-Za-z0-9])([A-Z0-9]{4,8}|\\d{4,8})(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
        private val CODE_HINT = listOf("验证码", "校验码", "动态码", "取件码", "取件")
        /** v1.7.34：裸 "code" 改为词边界匹配，barcode/postcode + 数字不再误判验证码保护类 */
        private val CODE_WORD = Regex("(?<![A-Za-z])code(?![A-Za-z])", RegexOption.IGNORE_CASE)
        private fun hasCodeHint(text: String): Boolean =
            CODE_HINT.any { text.contains(it, ignoreCase = true) } || CODE_WORD.containsMatchIn(text)

        /**
         * v1.7.22 短信识别：系统短信 App 包名（各大 ROM）。
         * 用 Telephony.Sms.getDefaultSmsPackage 拿默认短信应用作为首选，拿不到时用这份白名单兜底。
         */
        private val SMS_APP_PACKAGES = setOf(
            "com.android.messaging", "com.google.android.apps.messaging",
            "com.android.mms", "com.samsung.android.mms", "com.samsung.android.messaging",
            "com.miui.mms", "com.coloros.mms", "com.oppo.mms", "com.vivo.mms",
            "com.huawei.mms", "com.android.mms.service", "com.qiku.mms",
            "com.oplus.mms", "com.oneplus.mms", "com.honor.mms", "com.meizu.mms",
            "com.asus.mms", "com.lenovo.mms", "com.transsion.mms", "com.android.sms",
            "com.sec.android.app.sms"
        )

        /** v1.7.32：授权判定统一走全局豁免表 NoticePolicy（纯 Kotlin、可单测） */
        fun isAuthNotice(pkg: String, title: String, text: String): Boolean =
            com.xiaodou.notify.engine.NoticePolicy.isAuthNotice(pkg, title, text)

        /**
         * v1.7.34：只认默认短信应用 + 已知 ROM 短信包名精确表。
         * v1.7.35：从精确表移除 com.truecaller——它只有被系统设为默认短信应用时才视作短信，
         * 不再无条件全放行（避免第三方拨号/识别类 App 绕过用户规则）。
         */
        fun isSmsPackage(ctx: Context, pkg: String): Boolean {
            if (pkg in SMS_APP_PACKAGES) return true
            return try {
                android.provider.Telephony.Sms.getDefaultSmsPackage(ctx) == pkg
            } catch (e: Exception) { false }
        }

        /**
         * 营销短信判定（v1.7.26）：返回命中的原因标签，null=普通短信。
         * 1) 验证码短信受保护：含验证码上下文且不含强营销词时不判营销，避免误杀 106 通道验证码；
         * 2) 发送方号码（含 title / subText / infoText）为 106/95 企业通道或非个人手机号的企业长号；
         * 3) 含短链/网址；
         * 4) 命中强营销词；
         * 5) 企业签名【xxx】+ 推广/续费/到期/套餐等口径（七牛云云存储这类企业推广）。
         */
        fun smsMarketingReason(sbn: StatusBarNotification?, sender: String, body: String): String? {
            val extras = try { sbn?.notification?.extras } catch (e: Exception) { null }
            val sub = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
            val info = extras?.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString().orEmpty()
            return com.xiaodou.notify.engine.SmsMarketingPolicy.reason(sender, body, sub, info)
        }

        fun isMarketingSms(sbn: StatusBarNotification?, sender: String, body: String): Boolean =
            smsMarketingReason(sbn, sender, body) != null

        /**
         * v1.7.36：从 extras 提取正文（与主流程同源），供消除前内容复核与主流程共用。
         */
        fun extractTextFrom(extras: Bundle?): String {
            if (extras == null) return ""
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }?.let { return it }
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.takeIf { it.isNotBlank() }?.let { return it }
            val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            if (lines != null && lines.isNotEmpty()) {
                val joined = lines.joinToString(" | ") { it.toString() }
                if (joined.isNotBlank()) return joined
            }
            // MessagingStyle：取最后一条消息文本（android.messages 为 Parcelable[] Bundle）
            val msgs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                extras.getParcelableArray(Notification.EXTRA_MESSAGES, android.os.Parcelable::class.java)
            } else {
                @Suppress("DEPRECATION")
                extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            }
            if (!msgs.isNullOrEmpty()) {
                val last = msgs.lastOrNull()
                if (last is Bundle) {
                    val m = last.getCharSequence("text")?.toString()
                    if (!m.isNullOrBlank()) return m
                }
            }
            return ""
        }

        /** v1.7.36：主流程最终标题/正文（含 TITLE_BIG 与 ticker 兜底），用于消除前一致性复核 */
        fun titleTextOf(sbn: StatusBarNotification): Pair<String, String> {
            val extras = try { sbn.notification.extras } catch (e: Exception) { null }
            val rawTitle = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
                ?: extras?.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString() ?: ""
            val rawText = extractTextFrom(extras)
            val ticker = try { sbn.notification.tickerText?.toString() } catch (e: Exception) { null }
            val title = rawTitle.ifEmpty { ticker ?: "" }
            val text = rawText.ifEmpty { ticker ?: "" }
            return title to text
        }

        /** v1.7.36：同一版本判定 = key 相同 + postTime 相同 + 标题/正文一致 */
        fun isSamePosted(a: StatusBarNotification, b: StatusBarNotification): Boolean {
            if (a.key != b.key || a.postTime != b.postTime) return false
            return titleTextOf(a) == titleTextOf(b)
        }

        /**
         * v1.7.37：库中已有记录与本次通知内容是否一致（解密后比较标题/正文）。
         * 解密失败（DECRYPT_FAIL 占位或异常）一律按「不一致」处理：宁可更新并重走过滤，
         * 也不把已经换了内容的新通知当成重复回调跳过。
         */
        fun storedContentEquals(row: NotificationEntity, title: String, text: String): Boolean {
            return try {
                DedupePolicy.contentEquals(
                    CryptoHelper.decrypt(row.titleEnc), CryptoHelper.decrypt(row.textEnc), title, text
                )
            } catch (e: Exception) {
                false
            }
        }
        /** v1.7.20：滚动清理节流——避免每条通知都让 Room invalidate 整张 notifications 表 */
        @Volatile
        private var lastCleanupAt = 0L
    }

    override fun onCreate() {
        super.onCreate()
        connected = false
        instance = this
        // v1.7.12：不再有全局静音状态需要恢复（本 App 从不改系统铃声）
    }

    override fun onDestroy() {
        // v1.7.32：旧实例销毁不得清掉新实例或残留 connected=true
        if (instance === this) {
            instance = null
            connected = false
        }
        (applicationContext as? XiaodouApp)?.prefs?.listenerDisconnectedAt = System.currentTimeMillis()
        super.onDestroy()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        android.util.Log.d(TAG, "onListenerConnected: LISTENER REALLY CONNECTED")
        DiagnosticProbe.onListenerConnected(applicationContext)
        val app = applicationContext as? XiaodouApp
        if (app != null) {
            app.prefs.forceRebindFailCount = 0
            val disc = app.prefs.listenerDisconnectedAt
            // 断开超过 1 分钟视为可能漏记（FR-P4 漏记透明提示）
            if (disc > 0 && System.currentTimeMillis() - disc > 60_000L) {
                app.prefs.pendingMissedSince = disc
            }
            app.prefs.listenerDisconnectedAt = 0L
            app.prefs.listenerConnectedAt = System.currentTimeMillis()
            if (app.prefs.firstRunAt == 0L) app.prefs.firstRunAt = System.currentTimeMillis()
            // v1.7.33：补扫只补录、不过滤。断连期用户留在栏里的通知属于已见内容，
            // 走完整流水线会被收纳模式/营销/AI 消除，等于一连上就替用户清通知栏。
            app.appScope.launch {
                val active = try { activeNotifications } catch (e: Exception) { null } ?: return@launch
                val dao = app.database.notificationDao()
                val candidates = active.filter {
                    it.packageName != applicationContext.packageName && !PipelinePolicy.isGroupSummary(it.notification.flags)
                }
                if (candidates.size > 200) {
                    DiagnosticProbe.onBackgroundError("补扫仅补录最新 200 条，其余 ${candidates.size - 200} 条跳过")
                }
                candidates.take(200).forEach { sbn ->
                    val exists = try {
                        val sameId = dao.findIdByKeyAndPostTime(sbn.key, sbn.postTime)
                        if (sameId != null) {
                            // v1.7.37：同 key+同 postTime 也要内容一致才算已补录；内容变了走更新重录
                            val row = dao.getById(sameId)
                            val (t, x) = titleTextOf(sbn)
                            row != null && storedContentEquals(row, t, x)
                        } else dao.findIdByPackageAndPostTime(sbn.packageName, sbn.postTime) != null
                    } catch (e: Exception) { false }
                    if (!exists) onNotificationPosted(sbn, recordOnly = true)
                }
            }
        }
        KeepAliveService.start(applicationContext)
    }

    /**
     * 服务被系统解绑（进程回收/系统清理）时，尽可能立即请求重新绑定。
     * 权限仍在时 requestRebind 可恢复接管，无需用户手动往返系统设置。
     */
    override fun onListenerDisconnected() {
        connected = false
        android.util.Log.w(TAG, "onListenerDisconnected: LISTENER DETACHED")
        DiagnosticProbe.onListenerDisconnected(applicationContext)
        (applicationContext as? XiaodouApp)?.prefs?.listenerDisconnectedAt = System.currentTimeMillis()
        try {
            val cn = ComponentName(applicationContext, NotificationMonitorService::class.java)
            requestRebind(cn)
        } catch (e: Exception) { }
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        onNotificationPosted(sbn, false)
    }

    /** recordOnly=true：断连期补扫专用，只加密落库、不过滤、不消除用户栏里的通知 */
    private fun onNotificationPosted(sbn: StatusBarNotification, recordOnly: Boolean) {
        // v1.4.1 诊断探针：必须在「忽略自身通知」之前旁听，否则自测通知会被丢弃。
        // 只记录状态、不改通知正文、不影响任何后续处理链路。
        try { DiagnosticProbe.onNotificationSeen(applicationContext, sbn) } catch (e: Exception) { }
        android.util.Log.d(TAG, "onNotificationPosted: pkg=${sbn.packageName} connected=$connected")

        val app = applicationContext as? XiaodouApp ?: return
        val pkg = sbn.packageName
        if (pkg == applicationContext.packageName) return // 忽略自身通知
        // v1.7.36：分组摘要通知不单独落库/过滤，避免摘要与子通知重复记录、误消除整组
        if (PipelinePolicy.isGroupSummary(sbn.notification.flags)) return

        // 排除 App（FR-E8 两档语义）
        if (app.prefs.isExcluded(pkg) && app.prefs.excludeNoRecord) return

        val extras = sbn.notification.extras ?: Bundle()
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString() ?: ""
        // 正文多来源兜底：普通文本 → 大文本 → 多行文本 → MessagingStyle 最后一条 → ticker
        val text = extractText(extras)
        // 标题与正文都为空时，只要通知本身有效就记录（用应用名占位），避免漏记
        if (title.isEmpty() && text.isEmpty() && sbn.notification.tickerText.isNullOrEmpty()) {
            // 完全无可读内容的通知（如纯进度条）跳过，避免污染历史
            return
        }
        val finalTitle = title.ifEmpty { sbn.notification.tickerText?.toString() ?: "" }
        val finalText = text.ifEmpty { sbn.notification.tickerText?.toString() ?: "" }

        val appName = try {
            applicationContext.packageManager.getApplicationLabel(
                applicationContext.packageManager.getApplicationInfo(pkg, 0)
            ).toString()
        } catch (e: Exception) { pkg }

        val category = categorize(sbn, finalTitle, finalText)

        // v1.7.32：只在真正要消除通知时保存原 contentIntent（见 dismissVerified），
        // 避免为每条放行通知都缓存他 App 的 PendingIntent 令牌。
        app.appScope.launch {
            // v1.7.35：同 key 串行，避免同一通知的更新/消除并发互相覆盖
            KEY_LOCKS[(sbn.key.hashCode() and Int.MAX_VALUE) % KEY_LOCKS.size].withLock {
            // 排除第二档：记录但不过滤，直接落库后返回
            val excludedNoFilter = app.prefs.isExcluded(pkg) && !app.prefs.excludeNoRecord

            val ctx = MatchContext(
                pkg, appName, finalTitle, finalText, sbn.postTime,
                RuleEngine.deviceState(applicationContext).first,
                RuleEngine.deviceState(applicationContext).second
            )

            // 1) 加密落库（FR-H1）——加密失败拒绝存储，绝不落明文
            val postTime = if (sbn.postTime > 0) sbn.postTime else System.currentTimeMillis()
            val entity = try {
                NotificationEntity(
                    packageName = pkg,
                    appName = appName,
                    titleEnc = CryptoHelper.encrypt(finalTitle),
                    textEnc = CryptoHelper.encrypt(finalText),
                    timestamp = postTime,
                    channel = sbn.notification.channelId,
                    sysKey = sbn.key,
                    category = category
                )
            } catch (e: Exception) {
                // v1.7.25：加密失败不再静默吞掉，写入诊断探针以便一键定位（历史 0 条时必看）
                DiagnosticProbe.onRecordFail("encrypt: ${e.javaClass.simpleName}")
                return@launch // 加密失败：不落库，保护隐私
            }
            val dao = app.database.notificationDao()
            // v1.7.36：只对「同 key + 同 postTime」去重（同一条通知的重复回调）；
            // 同 key 但 postTime 变化 → 原地更新旧记录并重新走过滤，复用固定通知 id 的 App 不再被历史记录永久吞掉。
            // v1.7.37：同 key+同 postTime 但内容已变（App 原地刷新通知）→ 同样更新并重过滤，不能当重复回调跳过。
            val samePostId = try { dao.findIdByKeyAndPostTime(sbn.key, postTime) } catch (e: Exception) { null }
            val samePostRow = if (samePostId != null) {
                try { dao.getById(samePostId) } catch (e: Exception) { null }
            } else null
            val sameKeyRow = if (samePostId == null) {
                try { dao.findLatestByKey(sbn.key) } catch (e: Exception) { null }
            } else null
            val prevRow = samePostRow ?: sameKeyRow
            val sameKeySamePostTime = samePostId != null && samePostRow != null
            val sameContent = samePostRow != null && storedContentEquals(samePostRow, finalTitle, finalText)
            var saved: NotificationEntity = entity
            when (DedupePolicy.decide(sameKeySamePostTime, sameContent, prevRow != null)) {
                DedupePolicy.Action.SKIP_DUPLICATE -> return@launch
                DedupePolicy.Action.UPDATE_EXISTING -> {
                    val prev = prevRow!!
                    // 迟到的旧回调（postTime 早于库中版本）直接丢弃，不得用旧内容覆盖新版本
                    if (prev.timestamp > postTime) return@launch
                    // 原地覆盖：保留 id，清掉上一次的结果/标注/移除原因，随后重新走完整过滤流水线
                    saved = entity.copy(id = prev.id, marked = null, removedReason = null)
                    try {
                        dao.update(saved)
                    } catch (e: Exception) {
                        DiagnosticProbe.onRecordFail("update: ${e.javaClass.simpleName}")
                        return@launch
                    }
                    DiagnosticProbe.onRecorded()
                }
                DedupePolicy.Action.INSERT_NEW -> {
                    val newId = try {
                        dao.insert(entity)
                    } catch (e: Exception) {
                        DiagnosticProbe.onRecordFail("insert: ${e.javaClass.simpleName}")
                        return@launch
                    }
                    DiagnosticProbe.onRecorded()
                    saved = entity.copy(id = newId)
                }
            }
            val id = saved.id
            if (recordOnly) {
                dao.update(saved.copy(result = Result.KEPT, filterReason = "断连期补录（只记录不过滤）"))
                return@launch
            }
            // FR-E4：通知落库后主动刷新桌面小部件统计
            try { XiaodouWidgetProvider.refreshAll(applicationContext) } catch (e: Exception) { }

            // FR-H1 滚动清理：最旧优先（v1.7.20 起降频到 5 分钟一次，函数内部自行 countAll）
            try { performRollingCleanup(app) } catch (e: Exception) { }

            // v1.7.32 全局优先级表（P0-1 / P0-3 / P0-4 重构）：
            //   用户白名单 → 全局暂停 → VIP 守护 → 排除档位 → 系统反馈
            //   → KEEP 规则（可否决一切消除） → 全局保护类别（code/auth/call/media/ongoing）
            //   → 营销短信 → 学习放行 → 睡眠静默 → 收纳模式（普通短信豁免）
            //   → 智能静音 → 规则(DISMISS/MUTE 等) → 普通短信放行 → AI → 验证码复制
            // 所有消除段统一走 dismissSbn 实查，失败写「消除失败」且不改判为已收纳。

            // 消除并校验统一走成员方法 dismissVerified（Kotlin 不允许在 suspend lambda 内
            // 声明局部 suspend 函数，故提取为类方法）：只有系统通知确实消失才写「已收纳」，
            // 否则写「消除失败」并留痕，绝不假成功。

            // 1) 用户白名单（硬放行）：详情页点「标为正常」写入，只加密落库，不过滤
            if (app.prefs.isWhitelisted(pkg)) {
                dao.update(saved.copy(result = Result.KEPT, filterReason = "用户白名单（不过滤）"))
                maybeCodeCopy(app, category, finalTitle, finalText, saved)
                return@launch
            }

            // 2) 全局暂停过滤：真正「只记录不过滤」（睡眠场景改用独立 sleepSilence 标志）
            if (app.prefs.filterPaused) return@launch

            // 3) 重要通知守护（Pro）：命中守护词强制保留，优先级高于一切规则
            if (ProHelper.isActive(app.prefs) && app.prefs.vipGuardEnabled) {
                val words = app.prefs.vipWords()
                if (words.isNotEmpty()) {
                    val haystack = "$appName $finalTitle $finalText"
                    if (words.any { haystack.contains(it, ignoreCase = true) }) {
                        val guarded = saved.copy(
                            result = Result.KEPT,
                            filterReason = applicationContext.getString(R.string.vip_reason),
                            category = if (category == FeedbackNoticeFilter.CATEGORY) null else saved.category
                        )
                        dao.update(guarded)
                        return@launch
                    }
                }
            }

            if (excludedNoFilter) return@launch // 排除档位2：记录不过滤

            // 4) 系统操作反馈：不参与规则/AI/静音，也不占收纳盒名额
            if (category == FeedbackNoticeFilter.CATEGORY) {
                dao.update(saved.copy(filterReason = applicationContext.getString(R.string.feedback_reason)))
                return@launch
            }

            val rules = app.database.ruleDao().enabledRules()

            // 5) KEEP 规则前置：用户显式「保留」规则排在所有消除段之前，可否决营销/睡眠/收纳/AI
            val keepRule = rules.firstOrNull { it.action == Actions.KEEP && RuleEngine.matches(it, ctx) != null }
            if (keepRule != null) {
                dao.update(saved.copy(result = Result.KEPT, filterReason = "命中规则「${keepRule.name}」（保留）"))
                maybeCodeCopy(app, category, finalTitle, finalText, saved)
                return@launch
            }

            // 6) 全局保护类别：验证码/账号授权/来电/媒体/常驻永不进入任何消除段
            if (NoticePolicy.isProtected(category)) {
                dao.update(saved.copy(result = Result.KEPT, filterReason = "重要类别保护（${category}）"))
                maybeCodeCopy(app, category, finalTitle, finalText, saved)
                return@launch
            }

            // 7) 营销短信：仅在暂停/KEEP/保护类别之后执行，且必须实查消除成功
            val smsPkg = isSmsPackage(applicationContext, pkg)
            val smsReason = if (smsPkg) smsMarketingReason(sbn, finalTitle, finalText) else null
            if (smsPkg && smsReason != null) {
                if (!dismissVerified(dao, sbn, saved, appName, finalTitle, "营销短信")) return@launch
                dao.update(saved.copy(result = Result.RULE, filterReason = "营销短信（$smsReason，已收纳）"))
                DiagnosticProbe.onSmsDecision(pkg, "smsPkg=true reason=$smsReason -> 营销收纳")
                return@launch
            }
            // 8) 学习放行：v1.7.35 改为 30 天窗口 + 最近标注可撤销 + 严格多数，
            //    不再「一次标正常 => 永久整 App 放行」。普通短信放行后移到规则之后。
            val feedbackDao = app.database.aiFeedbackDao()
            val since = System.currentTimeMillis() - LearnPolicy.WINDOW_MS
            val normalHits = feedbackDao.countByPackageSince(pkg, 0, since)
            val spamHits = feedbackDao.countByPackageSince(pkg, 1, since)
            val lastLabel = feedbackDao.lastLabelForPackage(pkg)
            val lastMarkAt = feedbackDao.lastMarkAtForPackage(pkg) ?: 0L
            if (LearnPolicy.shouldAllow(normalHits, spamHits, lastLabel, System.currentTimeMillis(), lastMarkAt)) {
                dao.update(saved.copy(result = Result.KEPT, filterReason = "近期已学习为正常通知（放行）"))
                return@launch
            }

            // 9) 睡眠场景静默（独立标志 sleepSilence，与 filterPaused 解耦）
            if (app.prefs.sleepSilence) {
                if (!dismissVerified(dao, sbn, saved, appName, finalTitle, "睡眠静默")) return@launch
                dao.update(saved.copy(result = Result.RULE, filterReason = "睡眠静默（已收纳）"))
                if (smsPkg) DiagnosticProbe.onSmsDecision(pkg, "普通短信 -> 睡眠静默（已收纳）")
                return@launch
            }

            // 10) 收纳模式：普通通知默认折叠进「保护中」；v1.7.36 起普通短信豁免（PipelinePolicy.inboxFolds），
            //     否则默认收纳开启时普通短信会在这里先被折叠，根本走不到后面的「短信（正常提醒）」放行段。
            if (PipelinePolicy.inboxFolds(smsPkg, app.prefs.inboxMode)) {
                if (!dismissVerified(dao, sbn, saved, appName, finalTitle, "收纳模式")) return@launch
                dao.update(saved.copy(result = Result.RULE, filterReason = "已收纳（收纳模式）"))
                return@launch
            }

            // 11) 智能静音（FR-E2）
            if (ActionExecutor.shouldSmartMute(applicationContext, pkg, category, app.prefs)) {
                if (!dismissVerified(dao, sbn, saved, appName, finalTitle, "智能静音")) return@launch
                dao.update(saved.copy(result = Result.RULE, filterReason = "智能静音（已收纳）"))
                if (smsPkg) DiagnosticProbe.onSmsDecision(pkg, "普通短信 -> 智能静音（已收纳）")
                return@launch
            }

            // 12) 规则匹配（FR-R1）：消除类动作统一走 NoticePolicy.mayDismiss
            val match = RuleEngine.firstMatch(rules, ctx)
            if (match != null && NoticePolicy.mayDismiss(category, match.rule.action)) {
                val outcome = ActionExecutor.execute(
                    applicationContext, saved, match.rule.action, match.rule.actionParam,
                    finalText, finalTitle
                )
                if (outcome.applied && outcome.result == Result.RULE) {
                    dao.update(saved.copy(result = outcome.result, filterReason = outcome.reason))
                    if (smsPkg) DiagnosticProbe.onSmsDecision(pkg, "普通短信 -> 命中规则「${match.rule.name}」（${outcome.result}）")
                    if (app.prefs.undoEnabled && match.rule.action == Actions.DISMISS) {
                        NotificationBridge.showUndo(applicationContext, id, finalTitle)
                    }
                } else {
                    saved = saved.copy(filterReason = match.reason + "；" + outcome.reason)
                    dao.update(saved)
                    if (smsPkg) DiagnosticProbe.onSmsDecision(pkg, "普通短信 -> 命中规则「${match.rule.name}」未生效（${outcome.result}）")
                }
                maybeCodeCopy(app, category, finalTitle, finalText, saved)
                return@launch
            }

            // 12.5) v1.7.36：普通短信在睡眠/收纳（已豁免短信）/智能静音与规则之后、AI 之前放行。
            //       诊断只在真正走到放行段时写「正常提醒」，被前序阶段处理时不再误报。
            if (smsPkg) {
                DiagnosticProbe.onSmsDecision(pkg, "普通短信 -> 正常提醒")
                dao.update(saved.copy(result = Result.KEPT, filterReason = "短信（正常提醒）"))
                maybeCodeCopy(app, category, finalTitle, finalText, saved)
                return@launch
            }

            // 13) AI 打分（FR-A1/A3）：保护类别已在上方提前返回
            if (app.prefs.aiEnabled) {
                val feedback = app.database.aiFeedbackDao().recent(500)
                val model = SpamScorer.modelFor(feedback) { CryptoHelper.decrypt(it) }
                val score = SpamScorer.score(finalTitle, finalText, pkg, model)
                if (score >= app.prefs.aiThreshold && dismissVerified(dao, sbn, saved, appName, finalTitle, "AI 骚扰 $score%")) {
                    dao.update(saved.copy(result = Result.AI, score = score, filterReason = "AI 判定骚扰 $score%（已收纳）"))
                } else {
                    dao.update(saved.copy(score = score))
                }
            }

            // 14) 验证码复制（FR-E3） / 15) AI 闲置学习
            maybeCodeCopy(app, category, finalTitle, finalText, saved)
            maybeLearn(app)
            } // withLock（v1.7.35）
        }
    }


    /**
     * v1.7.32：消除并实查校验（P0-3）。所有消除段统一入口：
     * 消除前才保存原 contentIntent（避免为放行通知缓存他 App 令牌），
     * 双路取消后由 [NotificationBridge.cancelSbn] 用 activeNotifications 复核；
     * 系统未真正移除时写「消除失败」+ 诊断留痕，返回 false，调用方不得改判为已收纳。
     */
    private suspend fun dismissVerified(
        dao: com.xiaodou.notify.data.NotificationDao,
        sbn: StatusBarNotification,
        saved: NotificationEntity,
        appName: String,
        finalTitle: String,
        reason: String
    ): Boolean {
        // v1.7.36：消除前复核通知栏里同 key 的仍是本次评估的那一条（postTime + 内容一致）；
        // 已被 App 更新成新版本时绝不误删新通知，也不拿旧内容覆盖库里新版本（新回调会重走流水线）。
        val current = try { activeNotifications?.firstOrNull { it.key == sbn.key } } catch (e: Exception) { null }
        if (current != null && !isSamePosted(sbn, current)) {
            DiagnosticProbe.onDismissFail("$reason：通知已更新，放弃消除旧版本")
            return false
        }
        com.xiaodou.notify.util.RestoredIntentStore.save(sbn)
        val removed = dismissSbn(sbn)
        if (!removed) {
            DiagnosticProbe.onDismissFail(reason)
            dao.update(saved.copy(filterReason = "消除失败（$reason，通知仍保留）"))
            return false
        }
        foldAndRefresh(appName, finalTitle, reason)
        return true
    }

    /**
     * v1.7.32：双路消除 + activeNotifications 实查。
     * 三星/Android 17 上会话/分组短信通知用 key 单独取消有时无效，
     * 补一次 (packageName, tag, id) 精确取消，并实查确认通知确实消失。
     * 返回 false 表示系统未移除，调用方不得写「已收纳」。
     */
    private fun dismissSbn(sbn: StatusBarNotification): Boolean =
        NotificationBridge.cancelSbn(sbn.key, sbn.packageName, sbn.id, sbn.tag)

    /**
     * v1.7.17：把被静默消除的不重要通知收进「保护中」汇总通知。
     * 失败绝不影响主流程；只写收纳元数据 + 刷新通知栏，不碰系统铃声。
     */
    private fun foldAndRefresh(appName: String, title: String, reason: String) {
        try {
            FoldedNoticeStore.add(applicationContext, appName, title, reason)
            NotificationBridge.showFolded(applicationContext)
        } catch (e: Exception) { }
    }

    /**
     * 滚动清理：按保留窗口与条数上限，最旧优先（FR-H1）。
     * v1.7.20：原实现每条通知都执行 countAll + deleteBefore，而 DELETE 即使删 0 行
     * 也会让 Room invalidate 整张 notifications 表，历史页 observeAll 全表 Flow 随即
     * 重发一次；收纳模式下每条通知还会 insert + update，等于一次通知触发 3~4 次
     * 全量重算，滑动直接掉帧。改为 5 分钟最多一次：口径与功能不变，只是降频。
     */
    private suspend fun performRollingCleanup(app: XiaodouApp) {
        val now = System.currentTimeMillis()
        if (now - lastCleanupAt < 5 * 60_000L) return
        lastCleanupAt = now
        val dao = app.database.notificationDao()
        val total = dao.countAll()
        // v1.5.0 Pro 门控：免费版历史上限 5000 条 / 30 天，Pro 放开到用户设定值
        val isPro = ProHelper.isActive(app.prefs)
        val max = if (isPro) {
            app.prefs.maxRecords.coerceIn(1000, 500000)
        } else {
            app.prefs.maxRecords.coerceIn(1000, 5000).coerceAtMost(5000)
        }
        if (total > max) dao.deleteOldest(total - max)
        val days = if (isPro) app.prefs.retainDays else app.prefs.retainDays.coerceAtMost(30)
        if (days > 0) dao.deleteBefore(System.currentTimeMillis() - days * 86_400_000L)
    }

    /** AI 学习调度：仅在充电（且用户要求）时触发，两次至少间隔 6 小时（FR-A3） */
    private fun maybeLearn(app: XiaodouApp) {
        val now = System.currentTimeMillis()
        if (now - app.prefs.lastLearnAt < 6 * 3_600_000L) return
        val charging = RuleEngine.deviceState(applicationContext).first
        if (app.prefs.aiLearnOnlyCharging && !charging) return
        app.appScope.launch {
            val feedback = app.database.aiFeedbackDao().recent(500)
            if (feedback.size >= 10) {
                // v1.7.35：不再构建即丢弃（假学习），结果进入 SpamScorer 模型缓存供打分复用
                val model = SpamScorer.modelFor(feedback) { CryptoHelper.decrypt(it) }
                android.util.Log.d(TAG, "AI 模型已刷新：样本 ${feedback.size}，偏置 ${model.appSpamBias.size} 个 App，词 ${model.spamTokens.size} 个")
                app.prefs.lastLearnAt = System.currentTimeMillis()
            }
        }
    }

    /** 验证码识别与复制（FR-E3）：无法给他人通知加按钮时，降级为本 App 通知内一键复制 */
    private fun maybeCodeCopy(
        app: XiaodouApp, category: String?, title: String, text: String, entity: NotificationEntity
    ) {
        if (!app.prefs.codeCopyEnabled || category != "code") return
        val combined = "$title $text"
        if (!hasCodeHint(combined)) return
        val code = CODE_PATTERN.findAll(combined)
            .map { it.value }
            .firstOrNull { it.length in 4..8 } ?: return
        NotificationBridge.showCodeCopy(applicationContext, entity.id, code)
    }

    /**
     * 正文多来源兜底。很多 IM/社交 App 把正文放在不同字段，
     * 只取 EXTRA_TEXT 会漏掉大量通知，导致「来通知但历史里看不到」。
     */
    private fun extractText(extras: Bundle): String = extractTextFrom(extras)

    /** 通知类型分类：验证码 / 账号授权 / 常驻 / 媒体 / 普通（FR-H2 类型筛选） */
    private fun categorize(sbn: StatusBarNotification, title: String, text: String): String {
        val combined = "$title $text"
        if (hasCodeHint(combined) && CODE_PATTERN.containsMatchIn(combined)) return "code"
        if (isAuthNotice(sbn.packageName, title, text)) return "auth"
        if (sbn.isOngoing) return "ongoing"
        val cat = sbn.notification.category ?: ""
        if (cat == Notification.CATEGORY_TRANSPORT) return "media"
        if (cat == Notification.CATEGORY_CALL) return "call"
        val base = "normal"
        // v1.7.3：在常规分类之后判定系统操作反馈，命中则单独归类（仍走正常落库）
        return if (FeedbackNoticeFilter.isFeedbackNotice(sbn.packageName, title, text, base, sbn.isOngoing))
            FeedbackNoticeFilter.CATEGORY else base
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        // FR-H5：通知到达时已快照落库，移除后历史仍可查看。
        // 系统不提供可靠的「发送方撤回」判定，故统一如实标记为「已离开通知栏」，
        // 不虚构「已被撤回」结论（符合 PRD 不夸大能力边界）。
        // v1.7.20：改用 SQL 精确定位 id，不再为每条移除事件拉取 300 行含密文实体。
        val app = applicationContext as? XiaodouApp ?: return
        app.appScope.launch {
            val dao = app.database.notificationDao()
            val id = dao.findIdByKeyAndPostTime(sbn.key, sbn.postTime)
                ?: dao.findIdByPackageAndPostTime(sbn.packageName, sbn.postTime)
                ?: return@launch
            dao.setRemovedReason(id, "left_notification_shade")
        }
    }
}
