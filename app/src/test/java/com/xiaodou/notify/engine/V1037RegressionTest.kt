package com.xiaodou.notify.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.7.37：除纯策略取值外，直接锁定「策略表之外」的四处真实实现——
 * 1) 同 key + 同 postTime 但内容变化 → 更新重过滤（DedupePolicy + 内容比较）；
 * 2) 推迟请求码 requestCode 不再截断到 16 位；
 * 3) Daos.kt 去重查询的真实 SQL（读源码文本，不靠人肉核对）；
 * 4) NotificationMonitorService.kt 流水线阶段的实际先后、去重调用形态、SnoozeScheduler 的同步落盘。
 * 源码级断言失败说明有人改了实现却没同步契约——要么改回，要么连同本测试一起评审更新。
 */
class V1037RegressionTest {

    @Test
    fun sameKeySamePostTimeWithChangedContentUpdatesInsteadOfSkipping() {
        assertEquals(
            DedupePolicy.Action.SKIP_DUPLICATE,
            DedupePolicy.decide(sameKeySamePostTime = true, sameContent = true, sameKeyExists = true)
        )
        // v1.7.36 残留：App 原地更新通知，postTime 不变、内容已换 → 必须更新并重走过滤
        assertEquals(
            DedupePolicy.Action.UPDATE_EXISTING,
            DedupePolicy.decide(sameKeySamePostTime = true, sameContent = false, sameKeyExists = false)
        )
        // 同 key、postTime 变化：不管内容是否相同都更新旧记录
        assertEquals(
            DedupePolicy.Action.UPDATE_EXISTING,
            DedupePolicy.decide(sameKeySamePostTime = false, sameContent = true, sameKeyExists = true)
        )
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
    fun contentComparisonDetectsTitleOrTextChange() {
        assertTrue(DedupePolicy.contentEquals("标题", "正文", "标题", "正文"))
        assertFalse(DedupePolicy.contentEquals("标题", "正文", "标题", "正文2"))
        assertFalse(DedupePolicy.contentEquals("标题", "正文", "新标题", "正文"))
        assertFalse(DedupePolicy.contentEquals("", "正文", "标题", "正文"))
        assertFalse(DedupePolicy.contentEquals("标题", "", "标题", "正文"))
    }

    @Test
    fun snoozeRequestCodesStayUniqueBeyondSixteenBits() {
        val codes = (1L..70_000L).map { SnoozePlan.requestCode(it) }
        assertEquals(70_000, codes.toSet().size)
        // 旧写法 id and 0xFFFF：65537 与 1 撞号，后登记的闹钟会覆盖先登记的
        assertTrue(SnoozePlan.requestCode(65_537L) != SnoozePlan.requestCode(1L))
        assertTrue(SnoozePlan.requestCode(65_536L) != SnoozePlan.requestCode(0L))
    }

    @Test
    fun daosSourceLocksDedupeSql() {
        val src = source("data/Daos.kt")
        val samePost = queryFor(src, "findIdByKeyAndPostTime")
        assertTrue(samePost, Regex("sysKey\\s*=\\s*:key").containsMatchIn(samePost))
        assertTrue(samePost, Regex("timestamp\\s*=\\s*:postTime").containsMatchIn(samePost))
        assertTrue(samePost, Regex("\\bAND\\b").containsMatchIn(samePost))
        assertFalse("去重查询不得用 OR 放宽成同 key 任意记录: $samePost", Regex("\\bOR\\b", RegexOption.IGNORE_CASE).containsMatchIn(samePost))

        val latest = queryFor(src, "findLatestByKey")
        assertTrue(latest, Regex("sysKey\\s*=\\s*:key").containsMatchIn(latest))
        assertTrue(latest, latest.contains("ORDER BY timestamp DESC"))
        assertFalse("findLatestByKey 不得带 OR: $latest", Regex("\\bOR\\b", RegexOption.IGNORE_CASE).containsMatchIn(latest))

        val byId = queryFor(src, "getById")
        assertTrue(byId, Regex("WHERE\\s+id\\s*=\\s*:id").containsMatchIn(byId))

        // 旧回归查询已删除：只要历史里有同 key 记录就命中的 findIdForRemoved 不得回归
        assertFalse("findIdForRemoved 不得回归", Regex("fun\\s+findIdForRemoved\\b").containsMatchIn(src))
    }

    @Test
    fun serviceSourceLocksPipelineOrderAndDedupeCall() {
        val src = source("listener/NotificationMonitorService.kt")
        val marks = listOf(
            "// 9) 睡眠场景静默",
            "PipelinePolicy.inboxFolds(smsPkg, app.prefs.inboxMode)",
            "// 11) 智能静音",
            "// 12) 规则匹配",
            "DiagnosticProbe.onSmsDecision(pkg, \"普通短信 -> 正常提醒\")",
            "// 13) AI 打分",
            "// 14) 验证码复制"
        )
        val idx = marks.map { m ->
            val i = src.indexOf(m)
            assertTrue("通知服务源码缺少流水线标记: $m", i >= 0)
            i
        }
        // 睡眠 → 收纳(短信豁免) → 智能静音 → 规则 → 普通短信放行/诊断「正常提醒」→ AI → 验证码
        for (k in 1 until idx.size) {
            assertTrue("流水线顺序被改: ${marks[k - 1]} 应在 ${marks[k]} 之前", idx[k - 1] < idx[k])
        }
        // 去重决策必须带入内容比对，不得退回「同 key+同 postTime 直接跳过」
        assertTrue(src.contains("DedupePolicy.decide(sameKeySamePostTime, sameContent, prevRow != null)"))
        assertTrue(src.contains("storedContentEquals(samePostRow, finalTitle, finalText)"))
        // 补扫同样按内容是否一致判断「已补录」
        assertTrue(src.contains("row != null && storedContentEquals(row, t, x)"))
    }

    @Test
    fun schedulerSourceLocksSyncCommitAndFullIdRequestCode() {
        val src = source("engine/SnoozeScheduler.kt")
        assertTrue("登记必须同步 commit 落盘", src.contains("putString(KEY_PENDING, raw).commit()"))
        assertFalse("登记不得再用异步 apply 落盘", src.contains("putString(KEY_PENDING, raw).apply()"))
        assertFalse("requestCode 不得再截断到 16 位", src.contains("0xFFFF"))
        assertTrue(src.contains("SnoozePlan.requestCode(id)"))
    }

    /** 定位 DAO 方法的 @Query 文本：注解与自己那段之间的文本里不得再出现别的方法声明 */
    private fun queryFor(daoSource: String, method: String): String {
        val idx = daoSource.indexOf("fun $method(")
        assertTrue("Daos.kt 缺少方法 $method", idx >= 0)
        val before = daoSource.substring(0, idx)
        val q = before.lastIndexOf("@Query(")
        assertTrue("@Query 注解缺失: $method", q >= 0)
        val block = before.substring(q)
        assertFalse("$method 的 @Query 与方法之间隔着别的方法", Regex("\\bfun\\s+\\w+\\s*\\(").containsMatchIn(block))
        return block
    }

    private fun source(rel: String): String {
        val candidates = listOf(File("src/main/java/com/xiaodou/notify/$rel"), File("app/src/main/java/com/xiaodou/notify/$rel"))
        val f = candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("找不到源码文件 $rel（工作目录 ${File(".").absolutePath}）")
        return f.readText()
    }
}
