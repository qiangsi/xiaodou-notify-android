package com.xiaodou.notify.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.7.36：两个新回归（同 key 永久去重、普通短信被收纳折叠）与推迟持久化的纯逻辑回归测试 */
class V1036RegressionTest {

    @Test
    fun dedupeOnlyWhenKeyAndPostTimeBothMatch() {
        assertEquals(
            DedupePolicy.Action.SKIP_DUPLICATE,
            DedupePolicy.decide(sameKeySamePostTime = true, sameContent = true, sameKeyExists = true)
        )
        // 同 key、postTime 变化：必须更新旧记录并重新过滤，不能跳过（v1.7.35 回归）
        assertEquals(
            DedupePolicy.Action.UPDATE_EXISTING,
            DedupePolicy.decide(sameKeySamePostTime = false, sameContent = false, sameKeyExists = true)
        )
        assertEquals(
            DedupePolicy.Action.INSERT_NEW,
            DedupePolicy.decide(sameKeySamePostTime = false, sameContent = false, sameKeyExists = false)
        )
    }

    @Test
    fun plainSmsIsNotFoldedByDefaultInbox() {
        // 默认收纳开启：普通短信豁免，不在这里被折叠（v1.7.35 回归）
        assertFalse(PipelinePolicy.inboxFolds(smsPkg = true, inboxMode = true))
        assertTrue(PipelinePolicy.inboxFolds(smsPkg = false, inboxMode = true))
        assertFalse(PipelinePolicy.inboxFolds(smsPkg = false, inboxMode = false))
        assertFalse(PipelinePolicy.inboxFolds(smsPkg = true, inboxMode = false))
    }

    @Test
    fun plainSmsPassSitsAfterSilenceAndRuleStagesBeforeAi() {
        val pass = PipelinePolicy.Stage.PLAIN_SMS_PASS
        assertTrue(PipelinePolicy.before(PipelinePolicy.Stage.KEEP_RULE, PipelinePolicy.Stage.MARKETING_SMS))
        assertTrue(PipelinePolicy.before(PipelinePolicy.Stage.MARKETING_SMS, PipelinePolicy.Stage.LEARNED_ALLOW))
        assertTrue(PipelinePolicy.before(PipelinePolicy.Stage.LEARNED_ALLOW, PipelinePolicy.Stage.SLEEP))
        assertTrue(PipelinePolicy.before(PipelinePolicy.Stage.SLEEP, pass))
        assertTrue(PipelinePolicy.before(PipelinePolicy.Stage.INBOX, pass))
        assertTrue(PipelinePolicy.before(PipelinePolicy.Stage.SMART_MUTE, pass))
        assertTrue(PipelinePolicy.before(PipelinePolicy.Stage.RULE, pass))
        assertTrue(PipelinePolicy.before(pass, PipelinePolicy.Stage.AI))
    }

    @Test
    fun groupSummaryNotificationsAreRecognized() {
        assertTrue(PipelinePolicy.isGroupSummary(PipelinePolicy.FLAG_GROUP_SUMMARY))
        assertTrue(PipelinePolicy.isGroupSummary(PipelinePolicy.FLAG_GROUP_SUMMARY or 0x40))
        assertFalse(PipelinePolicy.isGroupSummary(0))
        assertFalse(PipelinePolicy.isGroupSummary(0x40))
    }

    @Test
    fun snoozePlanPersistsAcrossRestartAndConsumesOnce() {
        val raw0 = ""
        val raw1 = SnoozePlan.upsert(raw0, 42L, 1000L)
        assertEquals(listOf(SnoozePlan.Entry(42L, 1000L)), SnoozePlan.parse(raw1))
        val raw2 = SnoozePlan.upsert(raw1, 7L, 2000L)
        assertEquals(2, SnoozePlan.parse(raw2).size)
        // 同 id 重新推迟 → 覆盖到期时间，不产生重复条目
        val raw3 = SnoozePlan.upsert(raw2, 42L, 3000L)
        assertEquals(SnoozePlan.Entry(42L, 3000L), SnoozePlan.find(raw3, 42L))
        assertEquals(2, SnoozePlan.parse(raw3).size)
        // 到点触发只消费一次
        val raw4 = SnoozePlan.remove(raw3, 42L)
        assertEquals(null, SnoozePlan.find(raw4, 42L))
        assertEquals(1, SnoozePlan.parse(raw4).size)
        assertEquals(emptyList<SnoozePlan.Entry>(), SnoozePlan.parse("garbage:xx,abc"))
    }
}
