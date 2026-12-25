package com.xiaodou.notify.engine

/**
 * v1.7.32 营销短信判定（从 NotificationMonitorService 抽出，纯 Kotlin 可单测）。
 *
 * 设计原则（修复 P0-4 误杀银行/运营商服务短信）：
 * 1) 验证码在正文前 60 字内出现上下文 + 4~8 位独立 token，无条件保护；
 * 2) 授权/账号安全短信优先豁免；
 * 3) 106/95 企业号段或企业长号只是「企业通道」证据，不再单独判营销；
 * 4) 明确的推广/促销强词才可直接判营销；「账单/积分/到期/服务通知/产品/注册/开通/升级」
 *    等服务类词已从词表剔除，避免误杀【招商银行】账单、【中国移动】积分到期；
 * 5) 短链直接判营销；普通网址需配合企业签名或推广口径才判；
 * 6) 企业签名【xxx】+ 明确推广口径才判营销（七牛云云存储/免费试用/优惠券等仍会命中）。
 */
object SmsMarketingPolicy {

    /** 明确推广/促销词：命中即判营销（已剔除服务类弱词） */
    private val STRONG = listOf(
        "退订", "拒收", "回复TD", "回复退订", "点击链接", "免费领取", "恭喜您获得",
        "中奖", "限时抢购", "秒杀", "抢购", "特价", "优惠", "促销", "推广", "广告",
        "营销", "返现", "返利", "贷款", "博彩", "彩票", "折扣", "特惠", "钜惠",
        "满减", "立减", "优惠券", "代金券", "优惠码", "折扣码", "礼包", "豪礼",
        "免费", "领取", "赠送", "试用", "尊享", "专享", "低至", "最低", "限时",
        "活动", "订购", "立即购买", "马上抢", "抽奖", "分期", "免息", "邀请码",
        "额度提升", "借款", "云存储", "对象存储", "云服务器", "云主机", "CDN",
        "存储包", "资源包", "流量包", "免费试用", "续订"
    )

    /** 企业签名 + 这些口径才判营销（避免「套餐余量」「积分到期」「账单提醒」被误杀） */
    private val SIGNATURE_PROMO = listOf(
        "云存储", "对象存储", "云服务器", "云主机", "CDN", "存储包", "资源包",
        "流量包", "免费试用", "试用版", "优惠券", "代金券", "续订",
        "套餐优惠", "充值优惠", "积分兑换", "升级包", "推广", "促销", "赠送",
        "免费领取", "限时活动", "特惠", "满减", "立减", "抽奖"
    )

    private val CODE_HINT = listOf(
        "验证码", "校验码", "动态码", "取件码", "取件",
        "verification code", "one-time", "otp"
    )
    private val CODE_PATTERN = Regex(
        "(?<![A-Za-z0-9])([A-Z0-9]{4,8}|\\d{4,8})(?![A-Za-z0-9])",
        RegexOption.IGNORE_CASE
    )
    private val SHORT_LINK = Regex(
        "(?:t\\.cn|dwz\\.cn|url\\.cn|s\\.id|vb\\.cn|bit\\.ly|tinyurl\\.com)/|[a-z0-9]{2,6}\\.cn/",
        RegexOption.IGNORE_CASE
    )
    private val ANY_LINK = Regex("https?://|www\\.", RegexOption.IGNORE_CASE)
    private val ENTERPRISE_SIGNATURE = Regex("【[^】]{2,24}】|^\\[[^\\]]{2,24}\\]")

    /**
     * 返回命中的营销原因标签；null = 普通短信（正常提醒）。
     * @param sender 发件人号码或名称（title）
     * @param body 短信正文
     * @param sub 通知 subText（常为号码）
     * @param info 通知 infoText
     */
    fun reason(sender: String, body: String, sub: String = "", info: String = ""): String? {
        val all = "$sender $body $sub $info"
        if (NoticePolicy.isAuthNotice("", all, "")) return null

        // 验证码在前 60 字内即无条件保护，不受强营销词影响
        val head = body.take(60)
        if (CODE_HINT.any { head.contains(it, ignoreCase = true) } &&
            CODE_PATTERN.containsMatchIn(head)) return null

        val strong = STRONG.firstOrNull { all.contains(it, ignoreCase = true) }
        if (strong != null) return "强营销词"

        if (SHORT_LINK.containsMatchIn(all)) return "短链/推广链接"
        val hasSignature = ENTERPRISE_SIGNATURE.containsMatchIn(all)
        if (ANY_LINK.containsMatchIn(all) && (hasSignature || SIGNATURE_PROMO.any { all.contains(it, ignoreCase = true) })) {
            return "链接+推广口径"
        }
        if (hasSignature) {
            val promo = SIGNATURE_PROMO.firstOrNull { all.contains(it, ignoreCase = true) }
            if (promo != null) return "企业签名+推广口径"
        }
        return null
    }
}
