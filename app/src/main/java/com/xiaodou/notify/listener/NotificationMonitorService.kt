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
import com.xiaodou.notify.engine.FeedbackNoticeFilter
import com.xiaodou.notify.engine.FoldedNoticeStore
import com.xiaodou.notify.engine.MatchContext
import com.xiaodou.notify.engine.RuleEngine
import com.xiaodou.notify.engine.SpamScorer
import com.xiaodou.notify.util.DiagnosticProbe
import com.xiaodou.notify.util.ProHelper
import kotlinx.coroutines.launch

/**
 * 通知监听服务：产品技术底座。
 * onNotificationPosted → 加密落库 → 排除判定 → 规则匹配 → AI 打分 → 执行动作。
 */
class NotificationMonitorService : NotificationListenerService() {

    companion object {
        private const val TAG = "XiaodouDiag"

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
        fun forceRebind(context: Context) {
            val cn = ComponentName(context.applicationContext, NotificationMonitorService::class.java)
            try {
                val pm = context.applicationContext.packageManager
                pm.setComponentEnabledSetting(
                    cn,
                    android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    0
                )
                pm.setComponentEnabledSetting(
                    cn,
                    android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    android.content.pm.PackageManager.DONT_KILL_APP
                )
                android.util.Log.d(TAG, "forceRebind: component toggled")
            } catch (e: Exception) {
                android.util.Log.w(TAG, "forceRebind toggle failed: ${e.javaClass.simpleName}")
                rebindIfNeeded(context)
            }
        }

        /** 验证码识别正则：6~8 位数字（可含字母），独立成词或紧邻「验证码/.code」上下文 */
        private val CODE_PATTERN = Regex("(?<![A-Za-z0-9])([A-Z0-9]{4,8}|\\d{4,8})(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
        private val CODE_HINT = listOf("验证码", "校验码", "动态码", "code", "取件码", "取件")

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
            "com.truecaller", "com.sec.android.app.sms"
        )

        /** 营销短信特征词：命中即判营销（v1.7.24 扩充推广/促销/折扣/套餐/续费/链接等口径） */
        private val SMS_MARKETING_HINT = listOf(
            "退订", "拒收", "回T退", "回N退", "回复TD", "回复退订", "回TD", "回T", "回N",
            "点击链接", "点击查看详情", "查看详情", "戳这里", "扫码", "长按识别",
            "免费领取", "恭喜您获得", "中奖", "限时抢购", "秒杀", "抢购", "特价", "优惠",
            "促销", "推广", "广告", "营销", "返现", "返利", "贷款", "额度提升", "博彩",
            "彩票", "折扣", "特惠", "钜惠", "满减", "立减", "优惠券", "代金券", "优惠码",
            "折扣码", "礼包", "豪礼", "福利", "限时", "活动", "免费", "领取", "赠送",
            "套餐", "续费", "充值", "积分", "试用", "尊享", "专享", "低至", "最低",
            "仅剩", "订购", "立即购买", "马上抢", "官网", "公众号", "签到", "抽奖",
            "分期", "免息", "借款", "开户", "保险", "理财",
            // v1.7.26：云服务/企业服务推广口径（七牛云云存储等）——企业群发促销、续费、升级、试用
            "云存储", "对象存储", "云服务器", "云主机", "CDN", "域名", "存储包", "资源包",
            "流量包", "续订", "到期", "欠费", "免费试用", "试用版", "升级", "开通",
            "注册", "邀请码", "兑换", "账单", "商务", "商户", "商家", "产品", "服务通知"
        )

        /**
         * v1.7.26 / v1.7.30：账号授权 / 登录确认 / 安全验证类重要通知。
         * GitHub、GitLab、Google 服务授权、新设备登录确认一旦被收纳模式折叠，
         * 用户会直接错过账号安全操作，必须穿透收纳模式、睡眠静默、营销短信收纳、规则与 AI，
         * 正常响铃提醒。
         */
        private val AUTH_HINT = listOf(
            "授权登录", "账号授权", "账户授权", "设备授权", "授权确认", "确认授权",
            "授权访问", "允许此设备", "登录确认", "确认登录", "登录验证", "登录申请",
            "异地登录", "新设备登录", "账号安全", "账户安全", "安全验证", "二次验证",
            "两步验证", "身份验证", "授权码", "登录码", "passkey", "authorize",
            "authorization", "sign in", "log in", "login approval", "2fa", "two-factor",
            // v1.7.30：Google 服务授权 / 账号安全（中英常见措辞）
            "服务授权", "应用授权", "google 授权", "google授权", "授权 google",
            "google 账号", "google账号", "google 安全", "google account",
            "sign in with google", "access your google", "allow access",
            "verify it's you", "grant permission", "permission requested",
            "accounts.google.com"
        )
        private val AUTH_PACKAGES = setOf(
            "com.github.android", "com.gitlab.android",
            // v1.7.30：Google 服务授权常见来源
            "com.google.android.gms", "com.google.android.gm", "com.android.vending",
            "com.google.android.apps.authenticator2", "com.google.android.apps.restore"
        )
        private val AUTH_WORD = listOf(
            "授权", "登录", "验证", "安全", "允许", "确认",
            "authorize", "authorization", "sign in", "permission", "access",
            "security", "verify", "device", "code"
        )

        /** 强营销词：验证码短信里出现这些词才允许被判营销，避免误杀 106 通道验证码 */
        private val SMS_STRONG_MARKETING_HINT = listOf(
            "退订", "拒收", "回复TD", "回复退订", "点击链接", "免费领取", "恭喜您获得",
            "中奖", "限时抢购", "秒杀", "抢购", "特价", "优惠", "促销", "推广", "广告",
            "营销", "返现", "返利", "贷款", "博彩", "彩票", "折扣", "特惠", "钜惠",
            "满减", "立减", "优惠券", "代金券", "礼包", "豪礼", "免费", "套餐", "续费",
            "充值", "试用", "专享", "低至", "订购", "立即购买", "马上抢", "抽奖",
            // v1.7.26：企业云服务推广（七牛云云存储等）
            "云存储", "对象存储", "云服务器", "云主机", "CDN", "存储包", "资源包",
            "流量包", "续订", "免费试用", "优惠券", "代金券", "域名", "礼包"
        )

        /** v1.7.26 / v1.7.30：重要账号/授权通知判定（只做关键词匹配，不依赖任何模型训练） */
        fun isAuthNotice(pkg: String, title: String, text: String): Boolean {
            val all = "$title $text"
            if (AUTH_HINT.any { all.contains(it, ignoreCase = true) }) return true
            if (pkg in AUTH_PACKAGES && AUTH_WORD.any { all.contains(it, ignoreCase = true) }) return true
            // Google 服务授权兜底识别：任意 Google 系包名 + 授权词，
            // 或任意来源文本同时出现「google」与授权/登录/安全词（如 Google 授权邮件/网页通知）。
            val googlePkg = pkg.startsWith("com.google.") || pkg == "com.android.vending"
            if (googlePkg && AUTH_WORD.any { all.contains(it, ignoreCase = true) }) return true
            if (all.contains("google", ignoreCase = true) &&
                AUTH_WORD.any { all.contains(it, ignoreCase = true) }) return true
            return false
        }

        /** 判断是否为短信类通知：默认短信应用包名优先，白名单 + 包名特征兜底 */
        fun isSmsPackage(ctx: Context, pkg: String): Boolean {
            if (SMS_APP_PACKAGES.any { pkg == it || pkg.startsWith(it + ".") }) return true
            if (pkg.contains(".mms") || pkg.endsWith(".sms") || pkg.contains(".messaging")) return true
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
            val all = "$sender $body $sub $info"
            // v1.7.30：授权/账号安全类短信优先豁免，避免「accounts.google.com 授权链接」被当作含网址营销短信收纳
            if (isAuthNotice("", all, "")) return null
            val combinedForCode = "$sender $body"
            val isCode = CODE_HINT.any { combinedForCode.contains(it, ignoreCase = true) } &&
                CODE_PATTERN.containsMatchIn(combinedForCode)
            if (isCode && !SMS_STRONG_MARKETING_HINT.any { all.contains(it, ignoreCase = true) }) {
                return null
            }
            // 号码可能在 title / subText / infoText 任一处，逐一提取
            val whoList = listOf(sender, sub, info).map {
                it.trim().replace(Regex("[\\s\\-()（）【】\\[\\]]"), "").removePrefix("+86")
            }
            // 106/95 企业短信通道，或 8~20 位企业长号（排除 11 位个人手机号 1[3-9]xxxxxxxxx）
            for (who in whoList) {
                if (Regex("^(106|95)\\d{4,}$").matches(who)) return "企业号段106/95"
                if (who.length in 8..20 && who.all { it.isDigit() } &&
                    !Regex("^1[3-9]\\d{9}$").matches(who)) return "企业长号"
            }
            if (Regex("https?://|t\\.cn/|dwz\\.cn/|url\\.cn/|[a-z0-9]{2,6}\\.cn/", RegexOption.IGNORE_CASE)
                    .containsMatchIn(all)) return "含网址/短链"
            val strong = SMS_STRONG_MARKETING_HINT.firstOrNull { all.contains(it, ignoreCase = true) }
            if (strong != null) return "强营销词"
            // 企业签名 + 推广/服务口径：普通个人短信没有「【公司名】」签名，避免误伤
            if (Regex("【[^】]{2,24}】").containsMatchIn(all)) {
                val weak = SMS_MARKETING_HINT.firstOrNull { all.contains(it, ignoreCase = true) }
                if (weak != null) return "企业签名+推广口径"
            }
            return null
        }

        fun isMarketingSms(sbn: StatusBarNotification?, sender: String, body: String): Boolean =
            smsMarketingReason(sbn, sender, body) != null

        /** v1.7.20：滚动清理节流——避免每条通知都让 Room invalidate 整张 notifications 表 */
        @Volatile
        private var lastCleanupAt = 0L
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // v1.7.12：不再有全局静音状态需要恢复（本 App 从不改系统铃声）
    }

    override fun onDestroy() {
        instance = null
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
            val disc = app.prefs.listenerDisconnectedAt
            // 断开超过 1 分钟视为可能漏记（FR-P4 漏记透明提示）
            if (disc > 0 && System.currentTimeMillis() - disc > 60_000L) {
                app.prefs.pendingMissedSince = disc
            }
            app.prefs.listenerDisconnectedAt = 0L
            app.prefs.listenerConnectedAt = System.currentTimeMillis()
            if (app.prefs.firstRunAt == 0L) app.prefs.firstRunAt = System.currentTimeMillis()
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
        // v1.4.1 诊断探针：必须在「忽略自身通知」之前旁听，否则自测通知会被丢弃。
        // 只记录状态、不改通知正文、不影响任何后续处理链路。
        try { DiagnosticProbe.onNotificationSeen(applicationContext, sbn) } catch (e: Exception) { }
        android.util.Log.d(TAG, "onNotificationPosted: pkg=${sbn.packageName} connected=$connected")

        val app = applicationContext as? XiaodouApp ?: return
        val pkg = sbn.packageName
        if (pkg == applicationContext.packageName) return // 忽略自身通知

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

        // v1.7.28：拦截前同步保存原通知的 contentIntent（PendingIntent），
        // 保证任何 dismiss 发生前已落内存，供「恢复通知」原样绑定、点击直达原目标。
        com.xiaodou.notify.util.RestoredIntentStore.save(sbn)

        app.appScope.launch {
            // 排除第二档：记录但不过滤，直接落库后返回
            val excludedNoFilter = app.prefs.isExcluded(pkg) && !app.prefs.excludeNoRecord

            val ctx = MatchContext(
                pkg, appName, finalTitle, finalText, sbn.postTime,
                RuleEngine.deviceState(applicationContext).first,
                RuleEngine.deviceState(applicationContext).second
            )

            // 1) 加密落库（FR-H1）——加密失败拒绝存储，绝不落明文
            val entity = try {
                NotificationEntity(
                    packageName = pkg,
                    appName = appName,
                    titleEnc = CryptoHelper.encrypt(finalTitle),
                    textEnc = CryptoHelper.encrypt(finalText),
                    timestamp = if (sbn.postTime > 0) sbn.postTime else System.currentTimeMillis(),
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
            val id = try {
                dao.insert(entity)
            } catch (e: Exception) {
                DiagnosticProbe.onRecordFail("insert: ${e.javaClass.simpleName}")
                return@launch
            }
            DiagnosticProbe.onRecorded()
            var saved = entity.copy(id = id)
            // FR-E4：通知落库后主动刷新桌面小部件统计
            try { XiaodouWidgetProvider.refreshAll(applicationContext) } catch (e: Exception) { }

            // FR-H1 滚动清理：最旧优先（v1.7.20 起降频到 5 分钟一次，函数内部自行 countAll）
            try { performRollingCleanup(app) } catch (e: Exception) { }

            // v1.7.31 用户白名单（硬放行）：用户在详情页点「标为正常」即把该应用加入白名单。
            // 放在所有过滤（营销短信/睡眠静默/收纳模式/智能静音/规则/AI）之前，
            // 只加密落库，绝不对该应用的任何通知做任何拦截或消除。
            if (app.prefs.isWhitelisted(pkg)) {
                dao.update(saved.copy(result = Result.KEPT, filterReason = "用户白名单（不过滤）"))
                return@launch
            }

            // v1.6.0 重要通知守护（Pro）：命中守护词的通知强制保留，
            // 跳过规则匹配、AI 打分、智能静音等一切可能误杀的环节。
            // 这是拦截类 App 最大的焦虑点（怕漏重要通知），放在所有过滤之前优先级最高。
            if (ProHelper.isActive(app.prefs) && app.prefs.vipGuardEnabled) {
                val words = app.prefs.vipWords()
                if (words.isNotEmpty()) {
                    val haystack = "$appName $finalTitle $finalText"
                    if (words.any { haystack.contains(it, ignoreCase = true) }) {
                        // 用户显式守护的反馈通知按普通通知展示，不再受「默认隐藏」约束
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

            // v1.7.24 营销短信优先收纳：放在学习放行之前。
            // 之前为了让「普通短信不折叠」而把短信 App 标为「正常」，学习放行会放行该 App
            // 的全部通知，导致七牛云这类推广/促销短信一并漏拦。这里先只判营销短信，命中即
            // 静默消除进收纳盒；非营销短信不处理，继续往下走学习放行/短信 KEPT 放行。
            val smsPkg = isSmsPackage(applicationContext, pkg)
            val smsReason = if (smsPkg) smsMarketingReason(sbn, finalTitle, finalText) else null
            if (smsPkg && smsReason != null) {
                dismissSbn(sbn)
                foldAndRefresh(appName, finalTitle, "营销短信")
                dao.update(saved.copy(result = Result.RULE, filterReason = "营销短信（已收纳）"))
                DiagnosticProbe.onSmsDecision(pkg, "smsPkg=true reason=$smsReason -> 营销收纳")
                return@launch
            }
            if (smsPkg) {
                DiagnosticProbe.onSmsDecision(pkg, "smsPkg=true reason=普通短信 -> 正常提醒")
            }

            // v1.7.19 学习放行：用户在详情页把某个 App 标注为「正常通知」后，
            // 该 App 的后续通知直接放行，不再被收纳模式/睡眠静默/规则/AI 拦截。
            // 之前标注只写入 ai_feedback 供 AI 打分消费（且需充电重建模型才生效），
            // 而收纳模式在 AI 判定之前就 return，导致「标了正常，微信仍被折叠」。
            // 这里即时查表，写标注即刻生效；骚扰标注反超时自动撤销放行。
            val normalHits = app.database.aiFeedbackDao().countByPackage(pkg, 0)
            val spamHits = app.database.aiFeedbackDao().countByPackage(pkg, 1)
            if (normalHits > 0 && normalHits >= spamHits) {
                dao.update(saved.copy(result = Result.KEPT, filterReason = "已学习为正常通知（放行）"))
                return@launch
            }

            // v1.7.22 普通短信放行：普通短信正常提醒（不折叠），必须穿透收纳模式/睡眠静默/规则/AI。
            // 营销短信已在上方提前收纳，能走到这里的短信均为非营销。
            if (smsPkg && category !in setOf("code", "auth", "call")) {
                dao.update(saved.copy(result = Result.KEPT, filterReason = "短信（正常提醒）"))
                return@launch
            }

            // v1.7.26 重要账号/授权通知放行：GitHub 授权、登录确认、安全验证等必须提醒，
            // 放在睡眠静默与收纳模式之前，确保任何模式下都不会被折叠。
            if (category == "auth") {
                dao.update(saved.copy(result = Result.KEPT, filterReason = "重要账号/授权通知（放行）"))
                return@launch
            }

            // v1.7.12 睡眠场景静默：只把这条通知从通知栏静默消除，不改系统铃声。
            // 必须放在 filterPaused 之前（睡眠场景同时开着暂停过滤）；VIP 守护词已在上方穿透。
            // 验证码/账号授权/来电/媒体/常驻一律豁免，永不静默。
            if (app.prefs.sleepSilence && category !in setOf("code", "auth", "call", "media", "ongoing")) {
                dismissSbn(sbn)
                foldAndRefresh(appName, finalTitle, "睡眠静默")
                dao.update(saved.copy(result = Result.RULE, filterReason = "睡眠静默（已收纳）"))
                return@launch
            }

            // v1.7.3 系统操作反馈：照常加密落库，但不参与规则/AI/静音判定，
            // 避免截图这类提示消耗静音窗口或触发误拦截。默认在历史/统计中隐藏，开关打开才显示。
            if (category == FeedbackNoticeFilter.CATEGORY) {
                dao.update(saved.copy(filterReason = applicationContext.getString(R.string.feedback_reason)))
                return@launch
            }

            // FR-E4 全局暂停过滤：仅记录，不执行任何规则/AI/静音
            if (app.prefs.filterPaused) return@launch

            // v1.7.18 收纳模式（FilterBox 式白名单）：
            // 开启后，除豁免类（验证码/账号授权/来电/媒体/常驻）外，所有普通通知默认静默消除并折叠进
            // 「保护中」汇总，通知栏保持干净。VIP 守护词 / 排除 App / 账号授权已在上方提前放行。
            // 放在规则/AI 之前——收纳模式下无需再逐条判定营销/骚扰，结果都是收进盒子。
            // 关闭则回到原黑名单逻辑（继续往下走规则/AI/智能静音）。
            if (app.prefs.inboxMode && category !in setOf("code", "auth", "call", "media", "ongoing")) {
                dismissSbn(sbn)
                foldAndRefresh(appName, finalTitle, "收纳模式")
                dao.update(saved.copy(result = Result.RULE, filterReason = "已收纳（收纳模式）"))
                return@launch
            }

            // 2) 智能静音（FR-E2）：高频通知只静默消除「当前这一条」，绝不动系统铃声。
            // 历史照常加密落库（上面已完成），只把这条从通知栏移除，其它通知与铃声不受影响。
            if (ActionExecutor.shouldSmartMute(applicationContext, pkg, category, app.prefs)) {
                try { cancelNotification(sbn.key) } catch (e: Exception) { }
                foldAndRefresh(appName, finalTitle, "智能静音")
                dao.update(saved.copy(result = Result.RULE, filterReason = "智能静音（已收纳）"))
                return@launch
            }

            // 3) 规则匹配（FR-R1）
            val rules = app.database.ruleDao().enabledRules()
            val match = RuleEngine.firstMatch(rules, ctx)
            if (match != null) {
                val outcome = ActionExecutor.execute(
                    applicationContext, saved, match.rule.action, match.rule.actionParam,
                    finalText, finalTitle
                )
                if (outcome.applied && outcome.result == Result.RULE) {
                    dao.update(saved.copy(result = outcome.result, filterReason = outcome.reason))
                    // 5 秒撤销按钮（FR-E1）：消除且开启时
                    if (app.prefs.undoEnabled && match.rule.action == Actions.DISMISS) {
                        NotificationBridge.showUndo(applicationContext, id, finalTitle)
                    }
                } else {
                    saved = saved.copy(filterReason = match.reason + "；" + outcome.reason)
                    dao.update(saved)
                }
                // 验证码复制（FR-E3）：即使命中规则也尝试附加复制入口
                maybeCodeCopy(app, category, finalTitle, finalText, saved)
                return@launch
            }

            // 4) AI 打分（FR-A1/A3）
            if (app.prefs.aiEnabled) {
                val feedback = app.database.aiFeedbackDao().recent(500)
                val model = SpamScorer.buildModel(feedback) { CryptoHelper.decrypt(it) }
                val score = SpamScorer.score(finalTitle, finalText, pkg, model)
                if (score >= app.prefs.aiThreshold) {
                    try { cancelNotification(sbn.key) } catch (e: Exception) { }
                    foldAndRefresh(appName, finalTitle, "AI 骚扰 $score%")
                    dao.update(saved.copy(result = Result.AI, score = score, filterReason = "AI 判定骚扰 $score%（已收纳）"))
                } else {
                    dao.update(saved.copy(score = score))
                }
            }

            // 5) 验证码复制（FR-E3）
            maybeCodeCopy(app, category, finalTitle, finalText, saved)

            // 6) AI 闲置/充电学习（FR-A3）：低频触发，避免前台卡顿
            maybeLearn(app)
        }
    }


    /**
     * v1.7.26：双路消除通知。
     * 三星/Android 17 上会话/分组短信通知用 key 单独取消有时无效，
     * 补一次 (packageName, tag, id) 精确取消，确保推广短信真从通知栏消失。
     */
    private fun dismissSbn(sbn: StatusBarNotification) {
        try { cancelNotification(sbn.key) } catch (e: Exception) { }
        try { cancelNotification(sbn.packageName, sbn.tag, sbn.id) } catch (e: Exception) { }
    }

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
                SpamScorer.buildModel(feedback) { CryptoHelper.decrypt(it) }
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
        if (!CODE_HINT.any { combined.contains(it, ignoreCase = true) }) return
        val code = CODE_PATTERN.findAll(combined)
            .map { it.value }
            .firstOrNull { it.length in 4..8 } ?: return
        NotificationBridge.showCodeCopy(applicationContext, entity.id, code)
    }

    /**
     * 正文多来源兜底。很多 IM/社交 App 把正文放在不同字段，
     * 只取 EXTRA_TEXT 会漏掉大量通知，导致「来通知但历史里看不到」。
     */
    private fun extractText(extras: Bundle): String {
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

    /** 通知类型分类：验证码 / 账号授权 / 常驻 / 媒体 / 普通（FR-H2 类型筛选） */
    private fun categorize(sbn: StatusBarNotification, title: String, text: String): String {
        val combined = "$title $text"
        if (CODE_HINT.any { combined.contains(it, ignoreCase = true) } && CODE_PATTERN.containsMatchIn(combined)) return "code"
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
            val id = dao.findIdForRemoved(sbn.key, sbn.packageName, sbn.postTime).firstOrNull()
                ?: return@launch
            dao.setRemovedReason(id, "left_notification_shade")
        }
    }
}
