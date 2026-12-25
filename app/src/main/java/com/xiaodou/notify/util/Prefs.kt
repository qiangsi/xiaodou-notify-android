package com.xiaodou.notify.util

import android.content.Context
import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 应用设置。仅存开关与阈值，不含任何通知内容。 */
class Prefs(context: Context) {

    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("xiaodou_prefs", Context.MODE_PRIVATE)

    var aiEnabled: Boolean
        get() = sp.getBoolean(KEY_AI_ENABLED, true)
        set(value) = sp.edit().putBoolean(KEY_AI_ENABLED, value).apply()

    /** 是否已初始化开箱即用的默认过滤规则（仅首次安装执行） */
    var defaultRulesSeeded: Boolean
        get() = sp.getBoolean(KEY_DEFAULT_RULES_SEEDED, false)
        set(value) = sp.edit().putBoolean(KEY_DEFAULT_RULES_SEEDED, value).apply()

    var aiThreshold: Int
        // v1.7.35：阈值下限 50，避免拖到 0 后所有通知被 AI 收纳
        get() = sp.getInt(KEY_AI_THRESHOLD, 80).coerceIn(50, 100)
        set(value) = sp.edit().putInt(KEY_AI_THRESHOLD, value).apply()

    var undoEnabled: Boolean
        get() = sp.getBoolean(KEY_UNDO, true)
        set(value) = sp.edit().putBoolean(KEY_UNDO, value).apply()

    var smartMuteEnabled: Boolean
        get() = sp.getBoolean(KEY_SMART_MUTE, false)
        set(value) = sp.edit().putBoolean(KEY_SMART_MUTE, value).apply()

    var codeCopyEnabled: Boolean
        get() = sp.getBoolean(KEY_CODE_COPY, true)
        set(value) = sp.edit().putBoolean(KEY_CODE_COPY, value).apply()

    /**
     * 是否显示「系统操作反馈」通知（截图已保存 / 录屏 / 投屏等系统自动生成、用户无需专门查看的提示）。
     * 默认 false：此类通知照常加密落库，但在历史列表、统计与小部件中默认隐藏，
     * 仅在用户主动打开此开关后才显示。开关状态存 SharedPreferences，重启后保留。
     */
    var showFeedbackNotices: Boolean
        get() = sp.getBoolean(KEY_SHOW_FEEDBACK_NOTICES, false)
        set(value) = sp.edit().putBoolean(KEY_SHOW_FEEDBACK_NOTICES, value).apply()

    var guideShown: Boolean
        get() = sp.getBoolean(KEY_GUIDE_SHOWN, false)
        set(value) = sp.edit().putBoolean(KEY_GUIDE_SHOWN, value).apply()

    /** 排除 App 包名，逗号分隔 */
    var excludedApps: String
        get() = sp.getString(KEY_EXCLUDED, "") ?: ""
        set(value) = sp.edit().putString(KEY_EXCLUDED, value).apply()

    fun isExcluded(pkg: String): Boolean =
        excludedApps.split(",").any { it.isNotBlank() && it == pkg }

    /** 排除语义：true=不记录也不处理；false=记录但不做任何过滤（默认不记录） */
    var excludeNoRecord: Boolean
        get() = sp.getBoolean(KEY_EXCLUDE_MODE, true)
        set(value) = sp.edit().putBoolean(KEY_EXCLUDE_MODE, value).apply()

    /**
     * v1.7.31：用户显式白名单（详情页「标为正常」写入）。
     * 与「排除应用」分离，且不受情景模式还原影响；命中后穿透所有过滤（营销短信/睡眠静默/
     * 收纳模式/智能静音/规则/AI），只加密落库、完全不过滤。
     */
    var userWhitelist: String
        get() = sp.getString(KEY_USER_WHITELIST, "") ?: ""
        set(value) = sp.edit().putString(KEY_USER_WHITELIST, value).apply()

    fun whitelistedPackages(): Set<String> =
        userWhitelist.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    fun isWhitelisted(pkg: String): Boolean =
        pkg.isNotBlank() && whitelistedPackages().contains(pkg)

    fun addWhitelisted(pkg: String) {
        if (pkg.isBlank()) return
        val set = whitelistedPackages().toMutableSet()
        if (set.add(pkg)) userWhitelist = set.sorted().joinToString(",")
    }

    fun removeWhitelisted(pkg: String) {
        val set = whitelistedPackages().toMutableSet()
        if (set.remove(pkg)) userWhitelist = set.sorted().joinToString(",")
    }

    // —— FR-H1 历史滚动清理 ——
    /** 保留窗口（天），0=不限 */
    var retainDays: Int
        get() = sp.getInt(KEY_RETAIN_DAYS, 30)
        set(value) = sp.edit().putInt(KEY_RETAIN_DAYS, value).apply()

    /** 记录条数上限，超出按最旧优先清理 */
    var maxRecords: Int
        get() = sp.getInt(KEY_MAX_RECORDS, 50000)
        set(value) = sp.edit().putInt(KEY_MAX_RECORDS, value).apply()

    // —— FR-E2 智能静音可配 ——
    var muteThreshold: Int
        get() = sp.getInt(KEY_MUTE_THRESHOLD, 5)
        set(value) = sp.edit().putInt(KEY_MUTE_THRESHOLD, value).apply()

    var muteWindowSec: Int
        get() = sp.getInt(KEY_MUTE_WINDOW, 60)
        set(value) = sp.edit().putInt(KEY_MUTE_WINDOW, value).apply()

    var muteDurationSec: Int
        get() = sp.getInt(KEY_MUTE_DURATION, 30)
        set(value) = sp.edit().putInt(KEY_MUTE_DURATION, value).apply()

    /** v1.7.1：静音发起前的铃声模式，-1=当前没有由本模块发起的静音 */
    var muteOriginalMode: Int
        get() = sp.getInt(KEY_MUTE_ORIGINAL_MODE, -1)
        set(value) = sp.edit().putInt(KEY_MUTE_ORIGINAL_MODE, value).apply()

    /** v1.7.1：静音到期时刻（epoch ms），0=无进行中静音。进程重启后据此恢复 */
    var muteUntil: Long
        get() = sp.getLong(KEY_MUTE_UNTIL, 0L)
        set(value) = sp.edit().putLong(KEY_MUTE_UNTIL, value).apply()

    /** v1.7.1：静音来源（smart/rule），仅用于诊断，不参与判定 */
    var muteSource: String
        get() = sp.getString(KEY_MUTE_SOURCE, "") ?: ""
        set(value) = sp.edit().putString(KEY_MUTE_SOURCE, value).apply()

    /**
     * v1.7.13：旧版全局静音遗留状态是否已清理。
     * v1.7.1~v1.7.11 曾把整台手机设为静音，v1.7.12 改成按条静默消除后遗留状态无人处理，
     * 导致从旧版升级上来的手机一直停在静音。启动时做一次性恢复并置位，之后永不干预铃声。
     */
    var legacyMuteRecovered: Boolean
        get() = sp.getBoolean(KEY_LEGACY_MUTE_RECOVERED, false)
        set(value) = sp.edit().putBoolean(KEY_LEGACY_MUTE_RECOVERED, value).apply()

    // —— FR-E5 应用锁 ——
    var appLockEnabled: Boolean
        get() = sp.getBoolean(KEY_APP_LOCK, false)
        set(value) = sp.edit().putBoolean(KEY_APP_LOCK, value).apply()

    /** 应用锁有效期（分钟），0=每次都验证 */
    var appLockTimeoutMin: Int
        get() = sp.getInt(KEY_APP_LOCK_TIMEOUT, 1)
        set(value) = sp.edit().putInt(KEY_APP_LOCK_TIMEOUT, value).apply()

    var lastUnlockAt: Long
        get() = sp.getLong(KEY_LAST_UNLOCK, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_UNLOCK, value).apply()

    /** 监听服务最近一次连接到系统的时间（0=从未连接），用于设置页显示真实运行状态 */
    var listenerConnectedAt: Long
        get() = sp.getLong(KEY_LISTENER_CONNECTED_AT, 0L)
        set(value) = sp.edit().putLong(KEY_LISTENER_CONNECTED_AT, value).apply()

    /** 应用锁独立 PIN：仅保存加盐哈希，绝不存明文 */
    var appLockPinHash: String
        get() = sp.getString(KEY_APP_LOCK_PIN_HASH, "") ?: ""
        set(value) = sp.edit().putString(KEY_APP_LOCK_PIN_HASH, value).apply()

    /** PIN 加盐，首次设置 PIN 时生成并固定保存 */
    var appLockPinSalt: String
        get() = sp.getString(KEY_APP_LOCK_PIN_SALT, "") ?: ""
        set(value) = sp.edit().putString(KEY_APP_LOCK_PIN_SALT, value).apply()

    // —— v1.4.0 应用锁增强：离开时长 / 解锁方式 / 备用恢复 ——
    /**
     * 离开应用多久后重新进入才验证，单位毫秒。
     * 0 = 每次进入都验证（老行为）；15000 / 60000 / 180000 = 15秒 / 1分钟 / 3分钟。
     */
    var appLockAwayMs: Long
        get() = sp.getLong(KEY_APP_LOCK_AWAY_MS, 0L)
        set(value) = sp.edit().putLong(KEY_APP_LOCK_AWAY_MS, value).apply()

    /** 解锁方式：0=PIN/密码 1=生物识别(指纹/人脸) 2=两者皆可(默认) */
    var appLockMethod: Int
        get() = sp.getInt(KEY_APP_LOCK_METHOD, 2)
        set(value) = sp.edit().putInt(KEY_APP_LOCK_METHOD, value).apply()

    /** 退到后台的时刻（毫秒），离开时长判定由 AppLockPolicy 负责 */
    var lastBackgroundAt: Long
        get() = sp.getLong(KEY_LAST_BACKGROUND_AT, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_BACKGROUND_AT, value).apply()

    /** 备用恢复答案的加盐哈希：忘记 PIN 时凭安全问题重置，避免启用后无法恢复 */
    var recoveryHash: String
        get() = sp.getString(KEY_RECOVERY_HASH, "") ?: ""
        set(value) = sp.edit().putString(KEY_RECOVERY_HASH, value).apply()

    var recoverySalt: String
        get() = sp.getString(KEY_RECOVERY_SALT, "") ?: ""
        set(value) = sp.edit().putString(KEY_RECOVERY_SALT, value).apply()

    /** 备用恢复问题的索引（对应 LockRecovery.QUESTIONS），-1=未设置 */
    var recoveryQuestionIndex: Int
        get() = sp.getInt(KEY_RECOVERY_QUESTION, -1)
        set(value) = sp.edit().putInt(KEY_RECOVERY_QUESTION, value).apply()

    // —— FR-A3 离线学习调度 ——
    var aiLearnOnlyCharging: Boolean
        get() = sp.getBoolean(KEY_AI_LEARN_CHARGING, true)
        set(value) = sp.edit().putBoolean(KEY_AI_LEARN_CHARGING, value).apply()

    var lastLearnAt: Long
        get() = sp.getLong(KEY_LAST_LEARN, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_LEARN, value).apply()

    /** 首次启动时间，用于漏记提示的时段起点 */
    var firstRunAt: Long
        get() = sp.getLong(KEY_FIRST_RUN, 0L)
        set(value) = sp.edit().putLong(KEY_FIRST_RUN, value).apply()

    /** 监听服务断开时刻（用于漏记提示） */
    var listenerDisconnectedAt: Long
        get() = sp.getLong(KEY_LISTENER_DISCONNECTED, 0L)
        set(value) = sp.edit().putLong(KEY_LISTENER_DISCONNECTED, value).apply()

    /** 待提示的漏记起始时间，0=无 */
    var pendingMissedSince: Long
        get() = sp.getLong(KEY_PENDING_MISSED, 0L)
        set(value) = sp.edit().putLong(KEY_PENDING_MISSED, value).apply()

    // —— FR-E6 多主题 ——
    /** 深浅模式：0=跟随系统 1=浅色 2=深色 */
    var themeMode: Int
        get() = sp.getInt(KEY_THEME_MODE, 0)
        set(value) = sp.edit().putInt(KEY_THEME_MODE, value).apply()

    /** 配色索引：0=蓝 1=青绿 2=紫 3=珊瑚 4=燕麦 5=藕荷 6=藏青 */
    var themeColor: Int
        get() = sp.getInt(KEY_THEME_COLOR, 0)
        set(value) = sp.edit().putInt(KEY_THEME_COLOR, value).apply()

    /** 桌面图标索引：0=经典 1=极简铃铛 2=小豆荚 3=漏斗 4=信封 */
    var launcherIcon: Int
        get() = sp.getInt(KEY_LAUNCHER_ICON, 0)
        set(value) = sp.edit().putInt(KEY_LAUNCHER_ICON, value).apply()

    // —— v1.5.0 Pro 买断 ——
    /** 是否已成功激活过 Pro（周卡过期后仍为 true，靠到期时间判定有效性） */
    var proActivated: Boolean
        get() = sp.getBoolean(KEY_PRO_ACTIVATED, false)
        set(value) = sp.edit().putBoolean(KEY_PRO_ACTIVATED, value).apply()

    var proForever: Boolean
        get() = sp.getBoolean(KEY_PRO_FOREVER, false)
        set(value) = sp.edit().putBoolean(KEY_PRO_FOREVER, value).apply()

    /** 周卡到期时刻；永久版为 Long.MAX_VALUE */
    var proExpireAt: Long
        get() = sp.getLong(KEY_PRO_EXPIRE, 0L)
        set(value) = sp.edit().putLong(KEY_PRO_EXPIRE, value).apply()

    /** 已激活的码（仅用于展示，不参与校验） */
    var proCode: String
        get() = sp.getString(KEY_PRO_CODE, "") ?: ""
        set(value) = sp.edit().putString(KEY_PRO_CODE, value).apply()

    // —— v1.6.0 重要通知守护（Pro）——
    var vipGuardEnabled: Boolean
        get() = sp.getBoolean(KEY_VIP_GUARD_ENABLED, false)
        set(value) = sp.edit().putBoolean(KEY_VIP_GUARD_ENABLED, value).apply()

    /** 逗号分隔的守护词，匹配标题/正文/应用名 */
    var vipGuardWords: String
        get() = sp.getString(KEY_VIP_GUARD_WORDS, "") ?: ""
        set(value) = sp.edit().putString(KEY_VIP_GUARD_WORDS, value).apply()

    /** 解析后的守护词列表（去空白） */
    fun vipWords(): List<String> =
        vipGuardWords.split(",", "，").map { it.trim() }.filter { it.isNotEmpty() }

    // —— FR-E4 桌面小部件：全局暂停过滤 ——
    /** 暂停期间只记录不执行任何过滤/动作 */
    var filterPaused: Boolean
        get() = sp.getBoolean(KEY_FILTER_PAUSED, false)
        set(value) = sp.edit().putBoolean(KEY_FILTER_PAUSED, value).apply()

    /**
     * v1.7.12 睡眠场景静默：开启时把到来的通知逐条静默消除（不响铃不弹窗），
     * 但绝不改动系统铃声模式，来电/闹钟/媒体一律不受影响。仅由睡眠场景置位，退出即清除。
     */
    var sleepSilence: Boolean
        get() = sp.getBoolean(KEY_SLEEP_SILENCE, false)
        set(value) = sp.edit().putBoolean(KEY_SLEEP_SILENCE, value).apply()

    /**
     * v1.7.18「收纳模式」（FilterBox 式白名单）：开启后，除豁免类（验证码/来电/媒体/常驻/
     * 系统反馈）与 VIP 守护词/排除 App 外，所有普通通知默认静默消除并折叠进「保护中」汇总，
     * 通知栏保持干净。默认开启——用户要的就是通知栏不再罗列一堆不重要通知。
     * 关闭后回到原来的黑名单逻辑（只拦营销/骚扰/高频）。
     */
    var inboxMode: Boolean
        get() = sp.getBoolean(KEY_INBOX_MODE, true)
        set(value) = sp.edit().putBoolean(KEY_INBOX_MODE, value).apply()

    // —— v1.7.5 待办收件箱：延迟/重要的通知集中处理（仅存通知 id，不含正文）——
    /** 待办通知 id 集合（逗号分隔）。正文仍加密存于通知表，这里只引用 id。 */
    var todoIds: String
        get() = sp.getString(KEY_TODO_IDS, "") ?: ""
        set(value) = sp.edit().putString(KEY_TODO_IDS, value).apply()

    fun todoIdSet(): Set<Long> = todoIds.split(",").mapNotNull { it.toLongOrNull() }.toSet()

    fun addTodo(id: Long) {
        val set = todoIdSet().toMutableSet()
        if (set.add(id)) todoIds = set.joinToString(",")
    }

    fun removeTodo(id: Long) {
        val set = todoIdSet().toMutableSet()
        if (set.remove(id)) todoIds = set.joinToString(",")
    }

    fun isTodo(id: Long): Boolean = todoIdSet().contains(id)

    // —— v1.7.5 情景模式：一键组合 静音/暂停过滤/排除应用 ——
    /** 当前场景：0=未启用 1=专注 2=睡眠 3=通勤 */
    var sceneMode: Int
        get() = sp.getInt(KEY_SCENE_MODE, 0)
        set(value) = sp.edit().putInt(KEY_SCENE_MODE, value).apply()

    /** 进入场景前的开关快照（JSON），退出时精确还原，避免覆盖用户原设置 */
    var sceneBackup: String
        get() = sp.getString(KEY_SCENE_BACKUP, "") ?: ""
        set(value) = sp.edit().putString(KEY_SCENE_BACKUP, value).apply()

    // —— v1.4.1 诊断探针：只记录探针元数据与文本日志，不存储任何通知正文 ——
    /** 本次自测的随机标记；空=无进行中自测 */
    var probeToken: String
        get() = sp.getString(KEY_PROBE_TOKEN, "") ?: ""
        set(value) = sp.edit().putString(KEY_PROBE_TOKEN, value).apply()

    /** 自测发起时刻 */
    var probeStartAt: Long
        get() = sp.getLong(KEY_PROBE_START, 0L)
        set(value) = sp.edit().putLong(KEY_PROBE_START, value).apply()

    /** 自测结果：0=未开始 1=等待捕获 2=已捕获 */
    var probeState: Int
        get() = sp.getInt(KEY_PROBE_STATE, 0)
        set(value) = sp.edit().putInt(KEY_PROBE_STATE, value).apply()

    /** 会话观察是否激活（统计任意来源通知，用于验证监听链路） */
    var probeSessionActive: Boolean
        get() = sp.getBoolean(KEY_PROBE_SESSION, false)
        set(value) = sp.edit().putBoolean(KEY_PROBE_SESSION, value).apply()

    var probeSessionStartAt: Long
        get() = sp.getLong(KEY_PROBE_SESSION_START, 0L)
        set(value) = sp.edit().putLong(KEY_PROBE_SESSION_START, value).apply()

    /** 会话内捕获到的通知条数 */
    var probeSessionCount: Int
        get() = sp.getInt(KEY_PROBE_SESSION_COUNT, 0)
        set(value) = sp.edit().putInt(KEY_PROBE_SESSION_COUNT, value).apply()

    /** 会话内最后一次捕获的包名与时间 */
    var probeLastPkg: String
        get() = sp.getString(KEY_PROBE_LAST_PKG, "") ?: ""
        set(value) = sp.edit().putString(KEY_PROBE_LAST_PKG, value).apply()

    var probeLastAt: Long
        get() = sp.getLong(KEY_PROBE_LAST_AT, 0L)
        set(value) = sp.edit().putLong(KEY_PROBE_LAST_AT, value).apply()

    /** 探针事件日志（换行分隔，最多保留 40 条） */
    var probeLog: String
        get() = sp.getString(KEY_PROBE_LOG, "") ?: ""
        set(value) = sp.edit().putString(KEY_PROBE_LOG, value).apply()

    /** 追加一条带时间戳的探针事件（只写状态类信息，不写通知正文） */
    fun appendProbeLog(message: String) {
        val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val lines = probeLog.lines().filter { it.isNotBlank() }.toMutableList()
        lines.add("$ts $message")
        while (lines.size > 40) lines.removeAt(0)
        probeLog = lines.joinToString("\n")
    }

    /**
     * v1.7.15 铃声黑匣子：每次系统铃声模式变化（RINGER_MODE_CHANGED）抓一条现场证据。
     * 只写状态类信息，不含任何通知正文；环形保留最近 60 条。
     */
    var ringerTraceLog: String
        get() = sp.getString(KEY_RINGER_TRACE_LOG, "") ?: ""
        set(value) = sp.edit().putString(KEY_RINGER_TRACE_LOG, value).apply()

    /**
     * v1.7.21：通知渠道创建版本。ROM（尤其三星/华为）上 createNotificationChannel
     * 是跨进程 Binder 调用，5 个渠道每次冷启动都重建会明显拖慢启动。
     * 渠道创建后系统永久持久化，只需在「新增/改动渠道」时重建一次。
     */
    var channelsVersion: Int
        get() = sp.getInt(KEY_CHANNELS_VERSION, 0)
        set(value) = sp.edit().putInt(KEY_CHANNELS_VERSION, value).apply()

    /** v1.7.17 收纳盒：被静默消除的不重要通知元数据（时间|应用|标题|原因，环形 20 条） */
    var foldedNotices: String
        get() = sp.getString(KEY_FOLDED_NOTICES, "") ?: ""
        set(value) = sp.edit().putString(KEY_FOLDED_NOTICES, value).apply()

    /** 本 App 自己写铃声的时刻（epoch ms），用于给黑匣子事件打「本App」标记；0=从未 */
    var selfRingerChangeAt: Long
        get() = sp.getLong(KEY_SELF_RINGER_CHANGE_AT, 0L)
        set(value) = sp.edit().putLong(KEY_SELF_RINGER_CHANGE_AT, value).apply()

    /** 追加一条铃声黑匣子事件（环形保留 60 条） */
    fun appendRingerTrace(message: String) {
        val lines = ringerTraceLog.lines().filter { it.isNotBlank() }.toMutableList()
        lines.add(message)
        while (lines.size > 60) lines.removeAt(0)
        ringerTraceLog = lines.joinToString("\n")
    }

    /**
     * 性能打点开关（默认关闭）：仅在诊断页手动打开后记录切页 / inflate / 列表重算耗时。
     * 只写阶段名与毫秒数，不采集通知正文。重启后不保留，避免长期开启影响日常使用。
     */
    var perfTrace: Boolean
        get() = sp.getBoolean(KEY_PERF_TRACE, false)
        set(value) {
            sp.edit().putBoolean(KEY_PERF_TRACE, value).apply()
            PerfTracer.enabled = value
        }

    /** v1.7.32：强制重绑限频（1 小时 1 次，避免周期杀进程） */
    var lastForceRebindAt: Long
        get() = sp.getLong(KEY_LAST_FORCE_REBIND, 0L)
        set(value) = sp.edit().putLong(KEY_LAST_FORCE_REBIND, value).apply()

    var forceRebindFailCount: Int
        get() = sp.getInt(KEY_FORCE_REBIND_FAILS, 0)
        set(value) = sp.edit().putInt(KEY_FORCE_REBIND_FAILS, value).apply()

    /** v1.7.32：应用锁失败限流（持久化，防重启绕过） */
    var pinFailCount: Int
        get() = sp.getInt(KEY_PIN_FAIL_COUNT, 0)
        set(value) = sp.edit().putInt(KEY_PIN_FAIL_COUNT, value).apply()

    var pinLockedUntil: Long
        get() = sp.getLong(KEY_PIN_LOCKED_UNTIL, 0L)
        set(value) = sp.edit().putLong(KEY_PIN_LOCKED_UNTIL, value).apply()

    companion object {
        private const val KEY_AI_ENABLED = "ai_enabled"
        private const val KEY_DEFAULT_RULES_SEEDED = "default_rules_seeded"
        private const val KEY_AI_THRESHOLD = "ai_threshold"
        private const val KEY_UNDO = "undo_enabled"
        private const val KEY_SMART_MUTE = "smart_mute"
        private const val KEY_CODE_COPY = "code_copy"
        private const val KEY_SHOW_FEEDBACK_NOTICES = "show_feedback_notices"
        private const val KEY_GUIDE_SHOWN = "guide_shown"
        private const val KEY_EXCLUDED = "excluded_apps"
        private const val KEY_USER_WHITELIST = "user_whitelist_packages"
        private const val KEY_LAST_FORCE_REBIND = "last_force_rebind_at"
        private const val KEY_FORCE_REBIND_FAILS = "force_rebind_fails"
        private const val KEY_PIN_FAIL_COUNT = "pin_fail_count"
        private const val KEY_PIN_LOCKED_UNTIL = "pin_locked_until"
        private const val KEY_EXCLUDE_MODE = "exclude_no_record"
        private const val KEY_RETAIN_DAYS = "retain_days"
        private const val KEY_MAX_RECORDS = "max_records"
        private const val KEY_MUTE_THRESHOLD = "mute_threshold"
        private const val KEY_MUTE_WINDOW = "mute_window_sec"
        private const val KEY_MUTE_DURATION = "mute_duration_sec"
        private const val KEY_MUTE_ORIGINAL_MODE = "mute_original_mode"
        private const val KEY_MUTE_UNTIL = "mute_until"
        private const val KEY_MUTE_SOURCE = "mute_source"
        private const val KEY_LEGACY_MUTE_RECOVERED = "legacy_mute_recovered"
        private const val KEY_SLEEP_SILENCE = "sleep_silence"
        private const val KEY_APP_LOCK = "app_lock"
        private const val KEY_APP_LOCK_TIMEOUT = "app_lock_timeout_min"
        private const val KEY_LAST_UNLOCK = "last_unlock_at"
        private const val KEY_LISTENER_CONNECTED_AT = "listener_connected_at"
        private const val KEY_APP_LOCK_PIN_HASH = "app_lock_pin_hash"
        private const val KEY_APP_LOCK_PIN_SALT = "app_lock_pin_salt"
        private const val KEY_APP_LOCK_AWAY_MS = "app_lock_away_ms"
        private const val KEY_APP_LOCK_METHOD = "app_lock_method"
        private const val KEY_LAST_BACKGROUND_AT = "last_background_at"
        private const val KEY_RECOVERY_HASH = "recovery_hash"
        private const val KEY_RECOVERY_SALT = "recovery_salt"
        private const val KEY_RECOVERY_QUESTION = "recovery_question_index"
        private const val KEY_AI_LEARN_CHARGING = "ai_learn_charging"
        private const val KEY_LAST_LEARN = "last_learn_at"
        private const val KEY_FIRST_RUN = "first_run_at"
        private const val KEY_LISTENER_DISCONNECTED = "listener_disconnected_at"
        private const val KEY_PENDING_MISSED = "pending_missed_since"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_THEME_COLOR = "theme_color"
        private const val KEY_LAUNCHER_ICON = "launcher_icon"
        private const val KEY_PRO_ACTIVATED = "pro_activated"
        private const val KEY_PRO_FOREVER = "pro_forever"
        private const val KEY_PRO_EXPIRE = "pro_expire"
        private const val KEY_PRO_CODE = "pro_code"
        private const val KEY_FILTER_PAUSED = "filter_paused"
        private const val KEY_PROBE_TOKEN = "probe_token"
        private const val KEY_PROBE_START = "probe_start_at"
        private const val KEY_PROBE_STATE = "probe_state"
        private const val KEY_PROBE_SESSION = "probe_session_active"
        private const val KEY_PROBE_SESSION_START = "probe_session_start_at"
        private const val KEY_PROBE_SESSION_COUNT = "probe_session_count"
        private const val KEY_PROBE_LAST_PKG = "probe_last_pkg"
        private const val KEY_PROBE_LAST_AT = "probe_last_at"
        private const val KEY_PROBE_LOG = "probe_log"
        private const val KEY_RINGER_TRACE_LOG = "ringer_trace_log"
        private const val KEY_FOLDED_NOTICES = "folded_notices"
        private const val KEY_CHANNELS_VERSION = "channels_version"
        private const val KEY_INBOX_MODE = "inbox_mode"
        private const val KEY_SELF_RINGER_CHANGE_AT = "self_ringer_change_at"
        private const val KEY_PERF_TRACE = "perf_trace"
        private const val KEY_VIP_GUARD_ENABLED = "vip_guard_enabled"
        private const val KEY_VIP_GUARD_WORDS = "vip_guard_words"
        private const val KEY_TODO_IDS = "todo_ids"
        private const val KEY_SCENE_MODE = "scene_mode"
        private const val KEY_SCENE_BACKUP = "scene_backup"
    }
}
