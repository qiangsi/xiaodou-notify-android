package com.xiaodou.notify.engine

/**
 * v1.7.34 营销短信判定（纯 Kotlin 可单测）。
 *
 * v1.7.33 已修：验证码全文保护、删「账号安全」逃逸、强词分级、服务语境、短链白名单。
 * v1.7.34 收紧验收报告残留：
 *  1) DIRECT 拆「硬营销话术」与「服务语境可豁免词」，贷款审批/优惠券到账不再直接收纳；
 *  2) 服务结果语境去掉「提醒/客服/通知/查询」等宽泛词，营销写「活动提醒」不再整体逃逸；
 *  3) 弱推广词按不重叠区间计数，复合词（免费试用）不再双计制造伪证据；
 *  4) 验证码仍全文保护，短链仍只认已知服务。
 */
object SmsMarketingPolicy {

    /** 硬营销话术：命中即营销，服务语境也不能豁免（退订话术/中奖/抢购等） */
    private val DIRECT_HARD = listOf(
        "退订", "拒收", "回复TD", "回复退订", "回T退订", "点击链接", "免费领取", "恭喜您获得",
        "中奖", "限时抢购", "秒杀", "抢购", "抽奖", "返现", "邀请码",
        "博彩", "彩票", "立即购买", "马上抢"
    )

    /** 可能是服务结果的强词：仅在非服务语境下判营销 */
    private val DIRECT_AMBIGUOUS = listOf(
        "优惠券", "代金券", "优惠码", "折扣码", "礼包", "豪礼", "返利",
        "贷款", "借款", "免息", "额度提升"
    )

    /** 弱推广词：必须与第二条独立证据组合才判营销 */
    private val SOFT = listOf(
        "免费", "领取", "赠送", "试用", "尊享", "专享", "低至", "最低", "限时", "活动",
        "订购", "续订", "流量包", "云存储", "对象存储", "云服务器", "云主机", "CDN",
        "存储包", "资源包", "特价", "优惠", "折扣", "特惠", "钜惠", "满减", "立减",
        "推广", "促销", "广告", "营销"
    )

    /**
     * 强服务/交易结果语境：出现即不按营销处理（除非已命中硬营销话术）。
     * v1.7.34：剔除「提醒/客服/通知/查询/详询/查收」等可被营销文案随意附带的宽泛词。
     */
    private val SERVICE_RESULT = listOf(
        "成功", "已生效", "已开通", "已订购", "余量", "余额", "账单", "积分",
        "交易", "扣款", "入账", "还款", "请勿泄露", "失败", "已取消", "已退订", "验证码"
    )

    /** 弱服务措辞：不足以整体逃逸，只在组合证据判定时抬高门槛 */
    private val SERVICE_SOFT = listOf("提醒", "客服", "通知", "查询", "详询", "查收", "请查收")

    private val CODE_HINT = listOf(
        "验证码", "校验码", "动态码", "取件码", "取件",
        "verification code", "one-time", "otp"
    )
    private val CODE_PATTERN = Regex(
        "(?<![A-Za-z0-9])([A-Z0-9]{4,8}|\\d{4,8})(?![A-Za-z0-9])",
        RegexOption.IGNORE_CASE
    )
    /** 仅已知短链服务，不再用任意 .cn 域名通配直判 */
    private val SHORT_LINK = Regex(
        "(?:t\\.cn|dwz\\.cn|url\\.cn|s\\.id|vb\\.cn|bit\\.ly|tinyurl\\.com|goo\\.gl|is\\.gd|suo\\.im|m\\.tb\\.cn|tb\\.cn)/[A-Za-z0-9]{3,}",
        RegexOption.IGNORE_CASE
    )
    private val ANY_LINK = Regex("https?://|www\\.", RegexOption.IGNORE_CASE)

    /**
     * 弱词按不重叠区间计数：复合词「免费试用」只算 1 个证据，不再双计。
     * 用最长命中优先 + 区间合并，避免「免费」与「免费领取」重复计分。
     */
    private fun distinctSoftCount(all: String): Int {
        val ranges = mutableListOf<IntRange>()
        for (word in SOFT) {
            var from = 0
            while (true) {
                val at = all.indexOf(word, from, ignoreCase = true)
                if (at < 0) break
                ranges.add(at until (at + word.length))
                from = at + word.length
            }
        }
        if (ranges.isEmpty()) return 0
        val sorted = ranges.sortedWith(compareBy({ it.first }, { -it.last }))
        var count = 0
        var covered = -1
        for (r in sorted) {
            // 相邻（间隔 <= 1）也算同一处复合表达，例如「免费试用」只算 1 个证据
            if (r.first > covered + 1) {
                count++
                covered = r.last
            } else if (r.last > covered) {
                covered = r.last
            }
        }
        return count
    }

    /**
     * 返回命中的营销原因标签；null = 普通短信（正常提醒）。
     * @param sender 发件人号码或名称（title）
     */
    fun reason(sender: String, body: String, sub: String = "", info: String = ""): String? {
        val all = "$sender $body $sub $info"

        // 1) 验证码无条件保护：正文任意位置出现验证码上下文 + 独立 token
        if (CODE_HINT.any { body.contains(it, ignoreCase = true) } &&
            CODE_PATTERN.containsMatchIn(body)) return null

        // 2) 硬营销话术（服务语境也不能豁免）
        val hard = DIRECT_HARD.firstOrNull { all.contains(it, ignoreCase = true) }
        if (hard != null) return "强营销词:$hard"

        // 3) 强服务/交易结果语境：贷款审批、优惠券到账等不再被误收纳
        if (SERVICE_RESULT.any { all.contains(it, ignoreCase = true) }) return null

        // 4) 可能是服务结果的强词，此时已排除服务语境
        val ambiguous = DIRECT_AMBIGUOUS.firstOrNull { all.contains(it, ignoreCase = true) }
        if (ambiguous != null) return "强营销词:$ambiguous"

        // 5) 已知短链服务（推广链接）
        if (SHORT_LINK.containsMatchIn(all)) return "短链/推广链接"

        // 6) 弱推广词需组合证据：>=2 个不重叠弱词，或 1 个弱词 + 链接。
        //    v1.7.34：企业签名【xxx】太常见，不再算独立证据（原实现「免费试用」双计 + 签名即收纳）；
        //    带弱服务措辞（活动提醒等）时抬高门槛，防止营销整体逃逸。
        val soft = distinctSoftCount(all)
        val hasLink = ANY_LINK.containsMatchIn(all)
        val softService = SERVICE_SOFT.any { all.contains(it, ignoreCase = true) }
        val need = if (softService) 3 else 2
        if (soft >= need || (soft >= 1 && hasLink && !(softService && soft < 2))) {
            return "推广口径组合"
        }
        return null
    }
}
