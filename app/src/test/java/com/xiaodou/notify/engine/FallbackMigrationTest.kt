package com.xiaodou.notify.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.7.34：加密回迁最危险的重写补齐 JVM 自动化验收（纯逻辑，无 Android 依赖） */
class FallbackMigrationTest {

    private val fb = FallbackMigration.FB_PREFIX
    private val fail = FallbackMigration.DECRYPT_FAIL

    @Test
    fun decryptFailureSkipsRowAndNeverWritesBack() {
        val decrypt: (String) -> String = { if (it == fb + "broken") fail else "plain" }
        var encrypted = 0
        val encrypt: (String) -> String = { encrypted++; "KS:$it" }
        val row = FallbackMigration.Row(7L, fb + "broken", fb + "ok", null)
        val outcome = FallbackMigration.decide(row, decrypt, encrypt)
        assertTrue(outcome is FallbackMigration.Outcome.Skip)
        assertEquals(0, encrypted)   // 占位符绝不被再次加密写回
    }

    @Test
    fun keystoreDegradeDuringMigrationAborts() {
        val decrypt: (String) -> String = { "plain" }
        val encrypt: (String) -> String = { fb + "degraded" }
        val row = FallbackMigration.Row(9L, fb + "a", fb + "b", null)
        assertTrue(FallbackMigration.decide(row, decrypt, encrypt) is FallbackMigration.Outcome.Abort)
    }

    @Test
    fun normalRowWritesOnlyNonFallbackFields() {
        val decrypt: (String) -> String = { "plain" }
        val encrypt: (String) -> String = { "KS:$it" }
        val row = FallbackMigration.Row(3L, fb + "a", "already-ks", null)
        val outcome = FallbackMigration.decide(row, decrypt, encrypt)
        assertTrue(outcome is FallbackMigration.Outcome.Write)
        val u = (outcome as FallbackMigration.Outcome.Write).update
        assertEquals("KS:plain", u.titleEnc)
        assertEquals("already-ks", u.textEnc)   // 非 FB 字段原样保留
    }

    @Test
    fun cursorAdvancesByLastIdNotByWrittenCount() {
        val rows = (1L..5L).map { FallbackMigration.Row(it, fb + "a", fb + "b", null) }
        // 即使本批只成功写回 1 行，游标也必须到 5，下一批从 id>5 开始，不跳过整批
        val (cursor, more) = FallbackMigration.nextCursor(rows, 5)
        assertEquals(5L, cursor)
        assertTrue(more)
        val (cursor2, more2) = FallbackMigration.nextCursor(rows.take(3), 5)
        assertEquals(3L, cursor2)
        assertFalse(more2)
    }

    @Test
    fun pendingStateNeverLies() {
        assertTrue(FallbackMigration.shouldSetPending(12))       // 有 FB 行必须显眼告知
        assertFalse(FallbackMigration.shouldSetPending(0))
        assertFalse(FallbackMigration.shouldSetPending(-1))      // 查不动不推进状态
        assertTrue(FallbackMigration.shouldClearPending(0, 0))
        assertFalse(FallbackMigration.shouldClearPending(3, 0))  // 仍有 FB 行
        assertFalse(FallbackMigration.shouldClearPending(0, 2))  // 有失败行
    }
}
