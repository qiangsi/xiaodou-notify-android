package com.xiaodou.notify.engine

import com.xiaodou.notify.data.Actions
import com.xiaodou.notify.data.FilterRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.7.34：判定流水线基线回归测试（纯 JVM，无 Android 依赖） */
class PolicyTest {

    @Test
    fun protectedCategoriesNeverDismissed() {
        for (cat in listOf("code", "auth", "call", "media", "ongoing")) {
            assertTrue(NoticePolicy.isProtected(cat))
            assertTrue(NoticePolicy.isInboxExempt(cat))
            assertFalse(NoticePolicy.mayDismiss(cat, Actions.DISMISS))
            assertFalse(NoticePolicy.mayDismiss(cat, Actions.MUTE))
        }
        assertFalse(NoticePolicy.isProtected("normal"))
        assertFalse(NoticePolicy.isProtected(null))
        assertTrue(NoticePolicy.mayDismiss("normal", Actions.DISMISS))
        assertFalse(NoticePolicy.mayDismiss("code", Actions.KEEP))
        assertFalse(NoticePolicy.mayDismiss("auth", Actions.KEEP))
    }

    @Test
    fun authNoticeRequiresTrustedPackage() {
        assertTrue(NoticePolicy.isAuthNotice("com.github.android", "GitHub", "授权登录确认"))
        assertTrue(NoticePolicy.isAuthNotice("com.google.android.gms", "Google", "服务授权"))
        assertTrue(NoticePolicy.isAuthNotice("com.google.android.gms", "accounts.google.com", "授权访问"))
        // 任意 App 文案不得伪造 auth 保护类别
        assertFalse(NoticePolicy.isAuthNotice("com.any.app", "Google Account", "sign in"))
        assertFalse(NoticePolicy.isAuthNotice("com.spark.ad", "账号安全", "授权登录确认"))
        assertFalse(NoticePolicy.isAuthNotice("", "accounts.google.com", "授权访问"))
        // v1.7.34：com.google. 任意子包前缀不再可信
        assertFalse(NoticePolicy.isAuthNotice("com.google.android.foo", "提示", "确认"))
        assertFalse(NoticePolicy.isAuthNotice("com.google.evil.app", "账号安全", "授权登录确认"))
        assertTrue(NoticePolicy.isAuthNotice("com.google.android.gms.auth", "Google", "sign in"))
        // v1.7.34：国内支付/银行授权来源也在表内
        assertTrue(NoticePolicy.isAuthNotice("com.tencent.mm", "微信", "登录确认"))
        assertTrue(NoticePolicy.isAuthNotice("com.eg.android.AlipayGphone", "支付宝", "授权登录确认"))
    }

    @Test
    fun bankAndCarrierServiceSmsNotMarketed() {
        assertNull(SmsMarketingPolicy.reason("95555", "【招商银行】您尾号1234的账户本月的账单已生成，请查收。"))
        assertNull(SmsMarketingPolicy.reason("10086", "【中国移动】您的积分到期提醒：当前积分可作兑换查询，详询营业厅。"))
        assertNull(SmsMarketingPolicy.reason("1069099999", "【某快递】您的包裹已到达丰巢，取件码 582941，请及时取件。"))
        assertNull(SmsMarketingPolicy.reason("13800138000", "今晚几点到家？"))
        assertNull(SmsMarketingPolicy.reason("95555", "【某银行】免费提醒：本月账单已生成，详询客服。"))
        assertNull(SmsMarketingPolicy.reason("10086", "【中国移动】流量包订购成功，已生效。"))
        assertNull(SmsMarketingPolicy.reason("1069000000", "【某服务】您的套餐余量提醒，可查询。"))
        // v1.7.34：服务结果语境中的歧义强词不再直判营销
        assertNull(SmsMarketingPolicy.reason("95555", "【某银行】您的贷款审批已成功，请查收结果。"))
        assertNull(SmsMarketingPolicy.reason("1069000000", "【某商城】优惠券已到账，余额可查询。"))
        assertNull(SmsMarketingPolicy.reason("1069000000", "【某服务】流量包订购成功，免费试用已生效。"))
    }

    @Test
    fun marketingSmsStillCaught() {
        assertNotNull(SmsMarketingPolicy.reason("1069123456", "【七牛云】云存储限时特惠，免费试用存储包，点击链接领取优惠券"))
        assertNotNull(SmsMarketingPolicy.reason("1069888888", "【某商城】限时秒杀，全场折扣，回T退订"))
        assertNotNull(SmsMarketingPolicy.reason("1069333333", "【某服务】详情见 t.cn/A1b2C3d"))
        assertNotNull(SmsMarketingPolicy.reason("1069444444", "【某商城】账号安全提醒，点击链接领取优惠券"))
        // v1.7.34：营销写「活动提醒」不再靠宽泛服务词整体逃逸
        assertNotNull(SmsMarketingPolicy.reason("1069555555", "【某商城】限时活动提醒，全场立减，回复TD退订"))
        // 复合词不双计：单个「免费试用」+ 企业签名不足以判营销
        assertNull(SmsMarketingPolicy.reason("1069555555", "【某服务】免费试用"))
    }

    @Test
    fun shortCnDomainNoLongerAutoMarketing() {
        assertNull(SmsMarketingPolicy.reason("1069555555", "【某服务】详情见 ab.cn/notice"))
        assertNull(SmsMarketingPolicy.reason("1069555555", "【某服务】详情见 xy.cn/info"))
    }

    @Test
    fun verificationCodeAnywhereProtected() {
        assertNull(SmsMarketingPolicy.reason("1069555555", "【某银行】您的验证码为 482913，5分钟内有效，请勿泄露。"))
        val longBody = "【某银行】" + "账户变动通知，请留意近期交易明细并妥善保管个人信息。".repeat(3) + "动态码 817263，请勿泄露。"
        assertNull(SmsMarketingPolicy.reason("1069555555", longBody))
    }

    @Test
    fun ruleEngineKeepAndExclude() {
        val keep = FilterRule(
            name = "保护验证码", keywordInclude = "验证码", action = Actions.KEEP
        )
        val ctx = MatchContext("com.sms", "短信", "【银行】验证码 123456", "5分钟内有效", 0L, false, false)
        assertNotNull(RuleEngine.matches(keep, ctx))
        assertNotNull(RuleEngine.firstMatch(listOf(keep), ctx))

        val excluded = keep.copy(keywordExclude = "银行")
        assertNull(RuleEngine.matches(excluded, ctx))
        assertFalse(NoticePolicy.mayDismiss(null, keep.action))
    }

    @Test
    fun spamScorerSeparatesNormalAndSpam() {
        val model = SpamScorer.buildModel(emptyList()) { it }
        val normal = SpamScorer.score("快递已发货", "您的包裹已签收，取件码 8832", "com.sms", model)
        val spam = SpamScorer.score("限时抢购", "免费领取优惠券，秒杀折扣，立即购买", "com.ad", model)
        assertTrue("normal=$normal should be < spam=$spam", normal < spam)
        assertEquals(0, normal)
    }
}
