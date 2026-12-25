package com.xiaodou.notify.engine

/**
 * v1.7.32 全局通知优先级 / 豁免表。
 *
 * 所有会「消除原通知」的环节（营销短信、睡眠静默、收纳模式、智能静音、规则 DISMISS/MUTE、
 * AI 骚扰判定）必须统一查询 [isProtected]，绝不允许绕过本表误杀验证码、账号授权、
 * 来电、媒体播放或常驻通知；只有显式 KEEP 规则与用户白名单可以早于本表放行。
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

    /** 账号授权 / 登录确认 / 安全验证类重要通知关键词（与来源包名双条件或强措辞命中） */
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

    val AUTH_PACKAGES = setOf(
        "com.github.android", "com.gitlab.android",
        "com.google.android.gms", "com.google.android.gm", "com.android.vending",
        "com.google.android.apps.authenticator2", "com.google.android.apps.restore"
    )

    val AUTH_WORD = listOf(
        "授权", "登录", "验证", "安全", "允许", "确认",
        "authorize", "authorization", "sign in", "permission", "access",
        "security", "verify", "device", "code"
    )

    /** v1.7.32：重要账号/授权通知判定（纯字符串，可单测） */
    fun isAuthNotice(pkg: String, title: String, text: String): Boolean {
        val all = "$title $text"
        if (AUTH_HINT.any { all.contains(it, ignoreCase = true) }) return true
        if (pkg in AUTH_PACKAGES && AUTH_WORD.any { all.contains(it, ignoreCase = true) }) return true
        val googlePkg = pkg.startsWith("com.google.") || pkg == "com.android.vending"
        if (googlePkg && AUTH_WORD.any { all.contains(it, ignoreCase = true) }) return true
        if (all.contains("google", ignoreCase = true) &&
            AUTH_WORD.any { all.contains(it, ignoreCase = true) }) return true
        return false
    }
}
