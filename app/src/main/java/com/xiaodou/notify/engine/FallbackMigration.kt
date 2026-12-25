package com.xiaodou.notify.engine

/**
 * v1.7.34：Keystore 降级密文回迁的纯逻辑（无 Android 依赖，可 JVM 单测）。
 *
 * CryptoHelper 只负责 IO（DAO / Cipher / SP），所有安全不变量集中在此定义并被测试覆盖：
 *  - 解密失败或拿到占位符：整行跳过，绝不把占位符加密写回；
 *  - 加密结果仍是 FB:（Keystore 中途降级）：立刻中止整轮，不清状态、不删兜底密钥；
 *  - 游标只按本批最大 id 前进，绝不按已写回行数做 OFFSET 偏移（边改边翻页不跳批）；
 *  - 只有全部成功且库中 FB 行归零才允许清除待回迁标记；
 *  - 只要库里有 FB 行就必须置待回迁标记（覆盖从 v1.0.33 升级、标记从未写过的用户）。
 */
object FallbackMigration {

    const val FB_PREFIX = "FB:"
    const val DECRYPT_FAIL = "[内容已加密，当前无法解密]"

    data class Row(val id: Long, val titleEnc: String, val textEnc: String, val bigTextEnc: String?)
    data class Update(val titleEnc: String, val textEnc: String, val bigTextEnc: String?)

    sealed class Outcome {
        data class Write(val update: Update) : Outcome()
        object Skip : Outcome()
        object Abort : Outcome()
    }

    fun isFallback(v: String?): Boolean = v?.startsWith(FB_PREFIX) == true

    private fun decode(v: String, decrypt: (String) -> String): String =
        if (isFallback(v)) decrypt(v) else v

    /** decrypt / encrypt 由调用方注入，纯逻辑不接触 Cipher */
    fun decide(row: Row, decrypt: (String) -> String, encrypt: (String) -> String): Outcome {
        val title = decode(row.titleEnc, decrypt)
        val text = decode(row.textEnc, decrypt)
        val big = row.bigTextEnc?.let { decode(it, decrypt) }
        if (title == DECRYPT_FAIL || text == DECRYPT_FAIL || big == DECRYPT_FAIL) return Outcome.Skip
        val newTitle = if (isFallback(row.titleEnc)) encrypt(title) else row.titleEnc
        val newText = if (isFallback(row.textEnc)) encrypt(text) else row.textEnc
        val newBig = row.bigTextEnc?.let { if (isFallback(it)) encrypt(big!!) else it }
        if (isFallback(newTitle) || isFallback(newText) || isFallback(newBig)) return Outcome.Abort
        return Outcome.Write(Update(newTitle, newText, newBig))
    }

    /** 返回 (下一游标, 是否还有下一批)；游标恒为本批最后一行 id */
    fun nextCursor(batch: List<Row>, chunk: Int): Pair<Long, Boolean> =
        Pair(batch.last().id, batch.size >= chunk)

    fun shouldClearPending(remaining: Int, failures: Int): Boolean = remaining == 0 && failures == 0

    fun shouldSetPending(fbRows: Int): Boolean = fbRows > 0
}
