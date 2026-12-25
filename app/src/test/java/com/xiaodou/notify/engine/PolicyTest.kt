package com.xiaodou.notify.engine

import com.xiaodou.notify.data.Actions
import com.xiaodou.notify.data.AiFeedback
import com.xiaodou.notify.data.FilterRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.7.35：判定流水线基线回归测试（纯 JVM，无 Android 依赖） */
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
        assertFalse(NoticePolicy.isAuthNotice("com.any.app", "Google Account", "sign in"))
        assertFalse(NoticePolicy.isAuthNotice("com.spark.ad", "账号安全", "授权登录确认"))
        assertFalse(NoticePolicy.isAuthNotice("", "accounts.google.com", "授权访问"))
        assertFalse(NoticePolicy.isAuthNotice("com.google.android.foo", "提示", "确认"))
        assertFalse(NoticePolicy.isAuthNotice("com.google.evil.app", "账号安全", "授权登录确认"))
        assertTrue(NoticePolicy.isAuthNotice("com.google.android.gms.auth", "Google", "sign in"))
        assertTrue(NoticePolicy.isAuthNotice("com.tencent.mm", "微信", "登录确认"))
        assertTrue(NoticePolicy.isAuthNotice("com.eg.android.AlipayGphone", "支付宝", "授权登录确认"))
    }

    @Test
    fun googleAppsPrefixNoLongerWildcard() {
        // v1.7.35：com.google.android.apps. 任意子模块不再可信（误放行方向）
        assertFalse(NoticePolicy.isTrustedAuthPackage("com.google.android.apps.evil"))
        assertFalse(NoticePolicy.isAuthNotice("com.google.android.apps.evil", "提示", "确认"))
        assertTrue(NoticePolicy.isTrustedAuthPackage("com.google.android.apps.authenticator2"))
        assertTrue(NoticePolicy.isTrustedAuthPackage("com.google.android.gms.auth"))
        assertFalse(NoticePolicy.isTrustedAuthPackage("com.google.evil.app"))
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
        assertNull(SmsMarketingPolicy.reason("95555", "【某银行】您的贷款审批已成功，请查收结果。"))
        assertNull(SmsMarketingPolicy.reason("1069000000", "【某商城】优惠券已到账，余额可查询。"))
        assertNull(SmsMarketingPolicy.reason("1069000000", "【某服务】流量包订购成功，免费试用已生效。"))
    }

    @Test
    fun serviceContextExemptsHardWordsButMarketingCannotEscape() {
        // v1.7.35：抽奖/抢购/返现类硬词在服务结果语境下不再误杀
        assertNull(SmsMarketingPolicy.reason("95555", "【某银行】您的积分抽奖结果已成功，请查收。"))
        assertNull(SmsMarketingPolicy.reason("1069000000", "【某服务】您的返现已入账，请勿泄露。"))
        // 营销写「成功/积分」不再整体逃逸
        assertNotNull(SmsMarketingPolicy.reason("1069555555", "【某商城】积分兑换活动，限时秒杀"))
        assertNotNull(SmsMarketingPolicy.reason("1069555555", "【某商城】活动成功，全场立减，立即购买"))
    }

    @Test
    fun marketingSmsStillCaught() {
        assertNotNull(SmsMarketingPolicy.reason("1069123456", "【七牛云】云存储限时特惠，免费试用存储包，点击链接领取优惠券"))
        assertNotNull(SmsMarketingPolicy.reason("1069888888", "【某商城】限时秒杀，全场折扣，回T退订"))
        assertNotNull(SmsMarketingPolicy.reason("1069333333", "【某服务】详情见 t.cn/A1b2C3d"))
        assertNotNull(SmsMarketingPolicy.reason("1069444444", "【某商城】账号安全提醒，点击链接领取优惠券"))
        assertNotNull(SmsMarketingPolicy.reason("1069555555", "【某商城】限时活动提醒，全场立减，回复TD退订"))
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
        val keep = FilterRule(name = "保护验证码", keywordInclude = "验证码", action = Actions.KEEP)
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
        // 词表去重：单个「中奖」只算一次 18 分，不再双计
        assertEquals(18, SpamScorer.score("中奖", "", "com.x", model))
    }

    @Test
    fun spamScorerDecaysCachesAndLearnsChinese() {
        val now = 1_700_000_000_000L
        val fresh = (1..4).map {
            AiFeedback(id = it.toLong(), packageName = "com.ad", textEnc = "限时抢购优惠券", label = 1, timestamp = now)
        }
        val m1 = SpamScorer.buildModelAt(fresh, { it }, now)
        assertTrue(m1.appSpamBias.getValue("com.ad") > 0)
        assertTrue("中文 2-gram 应学到短语", m1.spamTokens.contains("优惠"))
        val cached1 = SpamScorer.modelFor(fresh, { it })
        assertSame("模型应缓存复用", cached1, SpamScorer.modelFor(fresh, { it }))
        assertTrue("缓存模型应含中文 2-gram", cached1.spamTokens.contains("优惠"))
        val old = fresh.map { it.copy(timestamp = now - 120L * 86_400_000L) }
        val m2 = SpamScorer.buildModelAt(old, { it }, now)
        assertTrue("旧标注偏置应衰减", m2.appSpamBias.getValue("com.ad") < m1.appSpamBias.getValue("com.ad"))
        assertFalse("少于 3 个样本不应产生永久偏置",
            SpamScorer.buildModelAt(fresh.take(2), { it }, now).appSpamBias.containsKey("com.ad"))
    }

    @Test
    fun learnPolicyRequiresRecentStrictMajority() {
        val now = 1_700_000_000_000L
        assertTrue(LearnPolicy.shouldAllow(3, 1, 0, now, now - 1000))
        assertFalse(">= 不再放行", LearnPolicy.shouldAllow(2, 2, 0, now, now - 1000))
        assertFalse("最近标骚扰立即撤销", LearnPolicy.shouldAllow(3, 1, 1, now, now - 1000))
        assertFalse("标注过期", LearnPolicy.shouldAllow(3, 1, 0, now, now - LearnPolicy.WINDOW_MS - 1))
        assertFalse(LearnPolicy.shouldAllow(0, 0, null, now, 0))
        assertFalse("无标注时间不放大行", LearnPolicy.shouldAllow(3, 1, 0, now, 0))
    }
}
