package com.xiaodou.notify.engine

/**
 * v1.7.33 全局通知优先级 / 豁免表；v1.7.34 收紧可信授权来源；v1.7.35 删除 apps 通配前缀。
 *
 * 所有会「消除原通知」的环节必须统一查询 [isProtected]，绝不允许绕过本表误杀验证码、
 * 账号授权、来电、媒体播放或常驻通知；只有显式 KEEP 规则与用户白名单可以早于本表放行。
 *
 * 可信授权来源采用精确包名表 + Play 服务子模块前缀。未列入的银行/第三方授权通知按普通通知处理，
 * 可能被收纳盒收起，但不会被静默丢弃；用户可在详情页「标为正常」加入白名单。
 *
 * 纯 Kotlin 无 Android 依赖，便于 JVM 单测覆盖。
 */
object NoticePolicy {

    /** 永不参与任何消除/收纳/静默判定的类别 */
    val PROTECTED: Set<String> = setOf("code", "auth", "call", "media", "ongoing")

    fun isProtected(category: String?): Boolean = category != null && category in PROTECTED

    /** 与 [isProtected] 同源，供收纳/睡眠段使用，避免各处豁免集漂移 */
    fun isInboxExempt(category: String?): Boolean = isProtected(category)

    /** 保护类通知即便命中了消除型规则也不得执行消除；KEEP 规则永远有效 */
    fun mayDismiss(category: String?, action: String): Boolean =
        action != com.xiaodou.notify.data.Actions.KEEP && !isProtected(category)

    /** 可信授权来源：精确包名表（GitHub / Google / 系统商店 / 主流账号服务 / 国内支付与银行） */
    val AUTH_PACKAGES = setOf(
        "com.github.android", "com.gitlab.android",
        "com.google.android.gms", "com.google.android.gm", "com.android.vending",
        "com.google.android.apps.authenticator2", "com.google.android.apps.restore",
        "com.google.android.apps.messaging", "com.google.android.apps.photos",
        "com.microsoft.office.outlook", "com.microsoft.office.officehub",
        "com.dropbox.android", "com.twitter.android", "com.linkedin.android",
        "com.tencent.mm", "com.eg.android.AlipayGphone", "com.unionpay",
        "com.icbc", "com.chinamworld.main", "com.cmbchina.ccd.pluto.cmbActivity",
        "com.android.bankabc", "com.yitong.mbank.psbc"
    )

    /**
     * v1.7.35：只放行 Google Play 服务子模块（系统签名），删掉
     * "com.google.android.apps." 任意子模块前缀——第三方只要包名形似 + 弱词即可升级为
     * auth 保护类别，属误放行方向。官方 apps 一律走上面的精确表。
     */
    private val AUTH_PREFIXES = listOf("com.google.android.gms.")

    fun isTrustedAuthPackage(pkg: String): Boolean =
        pkg in AUTH_PACKAGES || AUTH_PREFIXES.any { pkg.startsWith(it) }

    /** 重要账号/授权通知关键词（仅在可信包名下生效） */
    val AUTH_HINT = listOf(
        "授权登录", "账号授权", "账户授权", "设备授权", "授权确认", "确认授权",
        "授权访问", "允许此设备", "登录确认", "确认登录", "登录验证", "登录申请",
        "异地登录", "新设备登录", "账号安全", "账户安全", "安全验证", "二次验证",
        "两步验证", "身份验证", "授权码", "登录码", "passkey", "authorize",
        "authorization", "sign in", "log in", "login approval", "2fa", "two-factor",
        "服务授权", "应用授权", "google 授权", "google授权", "授权 google",
        "google 账号", "google账号", "google 安全", "google account",
        "sign in with google", "access your google", "allow access",
        "verify it's you", "grant permission", "permission requested",
        "accounts.google.com"
    )

    /** 兜底弱措辞：只在可信包名下与 AUTH_HINT 并列使用 */
    val AUTH_WORD = listOf(
        "授权", "登录", "验证", "安全", "允许", "确认",
        "authorize", "authorization", "sign in", "permission",
        "security", "verify", "2fa", "two-factor"
    )

    /** 只有可信来源的授权通知才升级为 auth；任意 App 文案不得伪造保护类别 */
    fun isAuthNotice(pkg: String, title: String, text: String): Boolean {
        if (!isTrustedAuthPackage(pkg)) return false
        val all = "$title $text"
        return AUTH_HINT.any { all.contains(it, ignoreCase = true) } ||
            AUTH_WORD.any { all.contains(it, ignoreCase = true) }
    }
}
