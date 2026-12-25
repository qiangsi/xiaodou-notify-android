package com.xiaodou.notify.engine

/**
 * v1.7.35：学习放行的纯逻辑（无 Android 依赖，可 JVM 单测）。
 *
 * 旧实现 countByPackage(pkg,0) >= countByPackage(pkg,1) 且 normalHits>0 即永久整 App 放行：
 * 一次标正常，此后该 App 所有通知永不过滤，标骚扰也难以撤销。
 * 现改为：30 天窗口内严格多数 + 最近一次标注必须是「正常」+ 标注不能过期。
 */
object LearnPolicy {

    /** 标注有效期：30 天，过期后自动失效，不再永久放行 */
    const val WINDOW_MS: Long = 30L * 24 * 60 * 60 * 1000

    /**
     * @param normalHits 窗口内标「正常」次数
     * @param spamHits   窗口内标「骚扰」次数
     * @param lastLabel  该 App 最近一次标注（0=正常，1=骚扰，null=无标注）
     * @param lastMarkAt 该 App 最近一次标注时间（0=未知）
     */
    fun shouldAllow(
        normalHits: Int,
        spamHits: Int,
        lastLabel: Int?,
        now: Long,
        lastMarkAt: Long
    ): Boolean {
        if (lastLabel == null || normalHits <= 0) return false
        if (lastLabel != 0) return false                       // 最近标骚扰立即撤销放行
        if (lastMarkAt <= 0) return false
        if (now - lastMarkAt > WINDOW_MS) return false          // 标注过期
        return normalHits > spamHits                            // 严格多数，>= 不再放行
    }
}
