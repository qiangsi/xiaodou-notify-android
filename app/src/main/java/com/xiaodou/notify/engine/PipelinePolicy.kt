package com.xiaodou.notify.engine

/**
 * v1.7.36：通知流水线顺序与收纳豁免的纯逻辑（无 Android 依赖，JVM 可单测）。
 *
 * 回归背景：v1.7.35 把普通短信放行移到规则之后，但睡眠/收纳/智能静音都在规则之前；
 * 默认收纳开启时普通短信先被收纳段折叠，永远走不到放行段，诊断却提前写了「正常提醒」。
 * 现约定：收纳模式豁免普通短信（[inboxFolds]），普通短信在睡眠/智能静音与规则之后、AI 之前放行；
 * 诊断只在真正走到放行段时记录。
 */
object PipelinePolicy {

    /** 流水线阶段（从先到后）；服务中各段顺序必须与本表一致，单测锁定 */
    enum class Stage {
        KEEP_RULE,
        PROTECTED,
        MARKETING_SMS,
        LEARNED_ALLOW,
        SLEEP,
        INBOX,
        SMART_MUTE,
        RULE,
        PLAIN_SMS_PASS,
        AI
    }

    val ORDER: List<Stage> = Stage.values().toList()

    fun before(a: Stage, b: Stage): Boolean = ORDER.indexOf(a) < ORDER.indexOf(b)

    /**
     * 收纳模式是否折叠该条通知。
     * 普通短信豁免（smsPkg=true → 永不折叠）；营销短信已在收纳段之前单独处理，不受影响。
     */
    fun inboxFolds(smsPkg: Boolean, inboxMode: Boolean): Boolean = inboxMode && !smsPkg

    /** Android Notification.FLAG_GROUP_SUMMARY = 0x00000200 */
    const val FLAG_GROUP_SUMMARY: Int = 0x00000200

    /** 分组摘要通知（系统自动生成的组容器）不单独落库/过滤 */
    fun isGroupSummary(flags: Int): Boolean = (flags and FLAG_GROUP_SUMMARY) != 0
}
