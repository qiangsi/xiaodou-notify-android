package com.xiaodou.notify.engine

import com.xiaodou.notify.data.Actions
import com.xiaodou.notify.data.AiFeedback
import com.xiaodou.notify.data.FilterRule
import com.xiaodou.notify.data.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.7.32：P0-1 / P0-4 判定流水线基线回归测试（纯 JVM，无 Android 依赖） */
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
        // KEEP 规则不属于任何消除段，对保护类同样恒不执行消除
        assertFalse(NoticePolicy.mayDismiss("code", Actions.KEEP))
        assertFalse(NoticePolicy.mayDismiss("auth", Actions.KEEP))
    }

    @Test
    fun authNoticeCoversGitHubAndGoogle() {
        assertTrue(NoticePolicy.isAuthNotice("com.github.android", "GitHub", "授权登录确认"))
        assertTrue(NoticePolicy.isAuthNotice("com.google.android.gms", "Google", "服务授权"))
        assertTrue(NoticePolicy.isAuthNotice("com.any.app", "Google Account", "sign in"))
        assertFalse(NoticePolicy.isAuthNotice("com.spark.ad", "限时促销", "点击领取优惠券"))
    }

    @Test
    fun bankAndCarrierServiceSmsNotMarketed() {
        assertNull(SmsMarketingPolicy.reason("95555", "【招商银行】您尾号1234的账户本月的账单已生成，请查收。"))
        assertNull(SmsMarketingPolicy.reason("10086", "【中国移动】您的积分到期提醒：当前积分可作兑换查询，详询营业厅。"))
        assertNull(SmsMarketingPolicy.reason("1069099999", "【某快递】您的包裹已到达丰巢，取件码 582941，请及时取件。"))
        assertNull(SmsMarketingPolicy.reason("13800138000", "今晚几点到家？"))
    }

    @Test
    fun marketingSmsStillCaught() {
        assertNotNull(SmsMarketingPolicy.reason("1069123456", "【七牛云】云存储限时特惠，免费试用存储包，点击链接领取优惠券"))
        assertNotNull(SmsMarketingPolicy.reason("1069888888", "【某商城】限时秒杀，全场折扣，回T退订"))
        assertNotNull(SmsMarketingPolicy.reason("1069333333", "【某服务】详情见 t.cn/A1b2C3d"))
    }

    @Test
    fun verificationCodeInHeadProtected() {
        assertNull(SmsMarketingPolicy.reason("1069555555", "【某银行】您的验证码为 482913，5分钟内有效，请勿泄露。"))
        assertTrue(NoticePolicy.isAuthNotice("", "accounts.google.com", "授权访问"))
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
