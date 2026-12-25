package com.xiaodou.notify.engine

/**
 * v1.7.33 营销短信判定（纯 Kotlin 可单测）。
 *
 * 修复验收报告 P0-4 残留：
 *  1) 验证码不再限定前 60 字，正文任意位置出现验证码上下文 + 独立码一律保护；
 *  2) 删掉「营销短信写账号安全整体逃逸」的宽松 auth 豁免（auth 已限定可信包名）；
 *  3) 强词分 DIRECT / SOFT 两级，单个弱词（免费/活动/领取/流量包/续订等）不再直判营销，
 *     【银行】免费提醒、【移动】流量包订购成功 不再误杀；
 *  4) 服务/交易结果语境（成功/账单/积分/余量/到期提醒等）直接按普通短信处理；
 *  5) 短链正则只列已知短链服务，删掉任意 [a-z0-9]{2,6}\\.cn/ 通配直判。
 */
object SmsMarketingPolicy {

    /** 明确营销动作词：单个命中即可判营销 */
    private val DIRECT = listOf(
        "退订", "拒收", "回复TD", "回复退订", "回T退订", "点击链接", "免费领取", "恭喜您获得",
        "中奖", "限时抢购", "秒杀", "抢购", "优惠券", "代金券", "优惠码", "折扣码",
        "礼包", "豪礼", "立即购买", "马上抢", "抽奖", "返现", "返利", "邀请码",
        "贷款", "博彩", "彩票", "免息", "额度提升", "借款"
    )

    /** 弱推广词：必须与第二条独立证据组合才判营销 */
    private val SOFT = listOf(
        "免费", "领取", "赠送", "试用", "尊享", "专享", "低至", "最低", "限时", "活动",
        "订购", "续订", "流量包", "云存储", "对象存储", "云服务器", "云主机", "CDN",
        "存储包", "资源包", "特价", "优惠", "折扣", "特惠", "钜惠", "满减", "立减",
        "推广", "促销", "广告", "营销"
    )

    /** 服务/交易结果语境：出现即不按营销处理（除非已命中明确营销动作词） */
    private val SERVICE_RESULT = listOf(
        "成功", "已生效", "已开通", "已订购", "余量", "余额", "账单", "积分", "到期提醒",
        "交易", "扣款", "入账", "还款", "详询", "客服", "请勿泄露", "查收", "请查收",
        "通知", "查询", "失败", "已取消", "已退订", "提醒", "验证码"
    )

    private val CODE_HINT = listOf(
        "验证码", "校验码", "动态码", "取件码", "取件",
        "verification code", "one-time", "otp"
    )
    private val CODE_PATTERN = Regex(
        "(?<![A-Za-z0-9])([A-Z0-9]{4,8}|\\d{4,8})(?![A-Za-z0-9])",
        RegexOption.IGNORE_CASE
    )
    /** v1.7.33：仅已知短链服务，不再用任意 .cn 域名通配直判 */
    private val SHORT_LINK = Regex(
        "(?:t\\.cn|dwz\\.cn|url\\.cn|s\\.id|vb\\.cn|bit\\.ly|tinyurl\\.com|goo\\.gl|is\\.gd|suo\\.im|m\\.tb\\.cn|tb\\.cn)/[A-Za-z0-9]{3,}",
        RegexOption.IGNORE_CASE
    )
    private val ANY_LINK = Regex("https?://|www\\.", RegexOption.IGNORE_CASE)
    private val ENTERPRISE_SIGNATURE = Regex("【[^】]{2,24}】|^\\[[^\\]]{2,24}\\]")

    /**
     * 返回命中的营销原因标签；null = 普通短信（正常提醒）。
     * @param sender 发件人号码或名称（title）
     */
    fun reason(sender: String, body: String, sub: String = "", info: String = ""): String? {
        val all = "$sender $body $sub $info"

        // 1) 验证码无条件保护：正文任意位置出现验证码上下文 + 独立 token
        if (CODE_HINT.any { body.contains(it, ignoreCase = true) } &&
            CODE_PATTERN.containsMatchIn(body)) return null

        // 2) 明确营销动作词
        val direct = DIRECT.firstOrNull { all.contains(it, ignoreCase = true) }
        if (direct != null) return "强营销词:$direct"

        // 3) 服务/交易结果语境一律不按营销处理，防误杀银行/运营商服务短信
        if (SERVICE_RESULT.any { all.contains(it, ignoreCase = true) }) return null

        // 4) 已知短链服务（推广链接）
        if (SHORT_LINK.containsMatchIn(all)) return "短链/推广链接"

        // 5) 弱推广词需组合证据：>=2 个弱词，或 1 个弱词 + 企业签名/链接
        val soft = SOFT.count { all.contains(it, ignoreCase = true) }
        val hasSignature = ENTERPRISE_SIGNATURE.containsMatchIn(all)
        if (soft >= 2 || (soft >= 1 && (hasSignature || ANY_LINK.containsMatchIn(all)))) {
            return "推广口径组合"
        }
        return null
    }
}
