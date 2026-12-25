package com.xiaodou.notify.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface NotificationDao {

    @Query("SELECT * FROM notifications ORDER BY timestamp DESC")
    fun observeAll(): Flow<List<NotificationEntity>>

    /** v1.7.32：只观察最新 limit 条，避免 25068 条全表 Flow 反复重发进内存 */
    @Query("SELECT * FROM notifications ORDER BY timestamp DESC LIMIT :limit")
    fun observePaged(limit: Int): Flow<List<NotificationEntity>>

    /**
     * v1.7.32：筛选与计数下推 SQL，只把当前窗口的实体读入内存。
     * :result=KEPT/FILTERED 或 null（全部）；:onlyLearned=1 只看已标注；
     * :from/:to 为左闭右开时间窗（0 表示不限）。
     */
    @Query("""
        SELECT * FROM notifications WHERE
          (:showFeedback = 1 OR COALESCE(category, '') != 'feedback')
          AND (:result IS NULL OR result = :result)
          AND (:excludeKept = 0 OR result != 'kept')
          AND (:category IS NULL OR category = :category)
          AND (:onlyLearned = 0 OR marked IS NOT NULL)
          AND (:from = 0 OR timestamp >= :from)
          AND (:to = 0 OR timestamp < :to)
        ORDER BY timestamp DESC LIMIT :limit OFFSET :offset
    """)
    suspend fun queryFiltered(
        showFeedback: Boolean, result: String?, excludeKept: Boolean, category: String?,
        onlyLearned: Boolean, from: Long, to: Long, limit: Int, offset: Int
    ): List<NotificationEntity>

    @Query("""
        SELECT COUNT(*) FROM notifications WHERE
          (:showFeedback = 1 OR COALESCE(category, '') != 'feedback')
          AND (:result IS NULL OR result = :result)
          AND (:excludeKept = 0 OR result != 'kept')
          AND (:category IS NULL OR category = :category)
          AND (:onlyLearned = 0 OR marked IS NOT NULL)
          AND (:from = 0 OR timestamp >= :from)
          AND (:to = 0 OR timestamp < :to)
    """)
    suspend fun countFiltered(
        showFeedback: Boolean, result: String?, excludeKept: Boolean, category: String?,
        onlyLearned: Boolean, from: Long, to: Long
    ): Int

    /** 概览计数单条 SQL 聚合，替代遍历全表内存统计 */
    @Query("""
        SELECT COUNT(*) AS total,
               COALESCE(SUM(CASE WHEN result = 'kept' THEN 1 ELSE 0 END), 0) AS kept,
               COALESCE(SUM(CASE WHEN marked IS NOT NULL THEN 1 ELSE 0 END), 0) AS learned
        FROM notifications
        WHERE (:showFeedback = 1 OR COALESCE(category, '') != 'feedback')
    """)
    suspend fun summaryVisible(showFeedback: Boolean): VisibleSummary

    @Query("SELECT * FROM notifications WHERE id IN (:ids) ORDER BY timestamp DESC")
    suspend fun byIds(ids: List<Long>): List<NotificationEntity>

    /** v1.7.33：Keystore 恢复后按 id 游标分批回迁降级密文，边改边翻页不会漏行 */
    @Query("SELECT * FROM notifications WHERE (titleEnc LIKE 'FB:%' OR textEnc LIKE 'FB:%' OR bigTextEnc LIKE 'FB:%') AND id > :afterId ORDER BY id ASC LIMIT :limit")
    suspend fun queryFallbackEncryptedAfter(afterId: Long, limit: Int): List<NotificationEntity>

    /** 库中仍存在的降级密文行数：回迁状态判定与收尾复核的唯一依据 */
    @Query("SELECT COUNT(*) FROM notifications WHERE titleEnc LIKE 'FB:%' OR textEnc LIKE 'FB:%' OR bigTextEnc LIKE 'FB:%'")
    suspend fun countFallbackEncrypted(): Int

    @Query("SELECT * FROM notifications WHERE id = :id")
    suspend fun getById(id: Long): NotificationEntity?

    /**
     * 按 id 集合取回待办关联的通知，避免统计页为数个待办 id 读取整张表。
     * Room 会对集合参数展开为 IN (...)，Android SQLite 变量上限 999，
     * 待办规模通常远小于此；调用方按 400 一批查询以稳妥兜底。
     */
    @Query("SELECT id, category FROM notifications WHERE id IN (:ids)")
    suspend fun categoryByIds(ids: List<Long>): List<IdCategory>

    @Query("SELECT * FROM notifications WHERE packageName = :pkg ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getByPackage(pkg: String, limit: Int): List<NotificationEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(item: NotificationEntity): Long

    @Update
    suspend fun update(item: NotificationEntity)

    @Delete
    suspend fun delete(item: NotificationEntity)

    @Query("UPDATE notifications SET marked = :label WHERE id = :id")
    suspend fun setMarked(id: Long, label: Int)

    @Query("UPDATE notifications SET removedReason = :reason WHERE id = :id")
    suspend fun setRemovedReason(id: Long, reason: String)

    /**
     * v1.7.36：去重必须精确到「同 sysKey + 同 postTime」。
     * 旧查询 `sysKey = :key OR (...)` 只要历史里有同 key 记录就命中，复用固定通知 id 的 App
     * 后续通知在历史保留期内永不落库、永不过滤。
     */
    @Query("SELECT id FROM notifications WHERE sysKey = :key AND timestamp = :postTime ORDER BY id DESC LIMIT 1")
    suspend fun findIdByKeyAndPostTime(key: String, postTime: Long): Long?

    /** v1.7.36：同 key 最新一条记录（postTime 变化时原地更新旧记录，不新增行） */
    @Query("SELECT * FROM notifications WHERE sysKey = :key ORDER BY timestamp DESC, id DESC LIMIT 1")
    suspend fun findLatestByKey(key: String): NotificationEntity?

    /** v1.7.36：旧记录 sysKey 为空时按「包名 + postTime」定位（移除事件兜底） */
    @Query("SELECT id FROM notifications WHERE packageName = :pkg AND timestamp = :postTime ORDER BY id DESC LIMIT 1")
    suspend fun findIdByPackageAndPostTime(pkg: String, postTime: Long): Long?

    @Query("SELECT COUNT(*) FROM notifications")
    suspend fun countAll(): Int

    @Query("SELECT COUNT(*) FROM notifications WHERE result = :result")
    suspend fun countByResult(result: String): Int

    @Query("SELECT packageName, COUNT(*) AS cnt FROM notifications WHERE timestamp >= :since GROUP BY packageName ORDER BY cnt DESC")
    suspend fun packageRank(since: Long): List<PackageCount>

    @Query("SELECT packageName, COUNT(*) AS cnt FROM notifications WHERE timestamp >= :since AND result = :result GROUP BY packageName ORDER BY cnt DESC")
    suspend fun packageRankByResult(since: Long, result: String): List<PackageCount>

    @Query("SELECT timestamp, result FROM notifications WHERE timestamp >= :since")
    suspend fun dailyRaw(since: Long): List<DailyRaw>

    // —— v1.7.3 系统操作提示：显示开关关闭时，从列表/统计中排除，但记录仍完整落库 ——
    // Room 把 Boolean 绑定为 0/1；:showFeedback=true 时不加限制，false 时排除 feedback 类。
    // 使用 COALESCE 让老数据（category 为 null）不受影响。

    @Query("SELECT COUNT(*) FROM notifications WHERE :showFeedback = 1 OR COALESCE(category, '') != 'feedback'")
    suspend fun countAllVisible(showFeedback: Boolean): Int

    @Query("SELECT COUNT(*) FROM notifications WHERE result = :result AND (:showFeedback = 1 OR COALESCE(category, '') != 'feedback')")
    suspend fun countByResultVisible(result: String, showFeedback: Boolean): Int

    @Query("SELECT packageName, COUNT(*) AS cnt FROM notifications WHERE timestamp >= :since AND (:showFeedback = 1 OR COALESCE(category, '') != 'feedback') GROUP BY packageName ORDER BY cnt DESC")
    suspend fun packageRankVisible(since: Long, showFeedback: Boolean): List<PackageCount>

    @Query("SELECT packageName, COUNT(*) AS cnt FROM notifications WHERE timestamp >= :since AND result = :result AND (:showFeedback = 1 OR COALESCE(category, '') != 'feedback') GROUP BY packageName ORDER BY cnt DESC")
    suspend fun packageRankByResultVisible(since: Long, result: String, showFeedback: Boolean): List<PackageCount>

    @Query("SELECT timestamp, result FROM notifications WHERE timestamp >= :since AND (:showFeedback = 1 OR COALESCE(category, '') != 'feedback')")
    suspend fun dailyRawVisible(since: Long, showFeedback: Boolean): List<DailyRaw>

    @Query("SELECT COUNT(*) FROM notifications WHERE marked IS NOT NULL AND (:showFeedback = 1 OR COALESCE(category, '') != 'feedback')")
    suspend fun countLearnedVisible(showFeedback: Boolean): Int

    @Query("SELECT COUNT(*) FROM notifications WHERE timestamp >= :since AND (:showFeedback = 1 OR COALESCE(category, '') != 'feedback')")
    suspend fun countSinceVisible(since: Long, showFeedback: Boolean): Int

    @Query("SELECT COUNT(*) FROM notifications WHERE timestamp >= :since AND result != 'kept' AND (:showFeedback = 1 OR COALESCE(category, '') != 'feedback')")
    suspend fun countFilteredSinceVisible(since: Long, showFeedback: Boolean): Int

    @Query("DELETE FROM notifications")
    suspend fun clearAll()

    @Query("DELETE FROM notifications WHERE timestamp < :before")
    suspend fun deleteBefore(before: Long)

    /** 滚动清理：保留最新 keep 条，删除其余最旧记录（FR-H1 最旧优先） */
    @Query("DELETE FROM notifications WHERE id IN (SELECT id FROM notifications ORDER BY timestamp ASC LIMIT :count)")
    suspend fun deleteOldest(count: Int)

    @Query("SELECT * FROM notifications WHERE result = :r AND marked IS NULL ORDER BY timestamp DESC LIMIT :limit")
    suspend fun unscored(r: String, limit: Int): List<NotificationEntity>

    @Query("SELECT * FROM notifications ORDER BY timestamp DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<NotificationEntity>

    /** v1.6.0 验证码保险箱：取所有验证码/取件码类通知，倒序 */
    @Query("SELECT * FROM notifications WHERE category = 'code' ORDER BY timestamp DESC LIMIT :limit")
    suspend fun codeVault(limit: Int): List<NotificationEntity>

    @Query("SELECT COUNT(*) FROM notifications WHERE category = 'code'")
    suspend fun codeVaultCount(): Int

    /** 按时间范围+App 筛选导出（FR-H6）：分批流式读取，避免整表进内存 OOM */
    @Query("SELECT * FROM notifications WHERE timestamp >= :from AND timestamp <= :to AND (:pkg = '' OR packageName = :pkg) ORDER BY timestamp DESC LIMIT :limit OFFSET :offset")
    suspend fun queryForExport(from: Long, to: Long, pkg: String, limit: Int, offset: Int): List<NotificationEntity>

    /** 按日聚合统计（FR-S2）：返回每天总数与过滤数 */
    @Query("SELECT timestamp, result FROM notifications WHERE timestamp >= :since ORDER BY timestamp ASC")
    suspend fun statsForDaily(since: Long): List<DailyRaw>

    /** 指定 App 在近 N 条的过滤/保留分布（FR-S1 分口径） */
    @Query("SELECT result, COUNT(*) AS cnt FROM notifications WHERE timestamp >= :since AND (:pkg = '' OR packageName = :pkg) GROUP BY result")
    suspend fun resultBreakdown(since: Long, pkg: String): List<ResultCount>

    @Query("SELECT COUNT(*) FROM notifications WHERE marked IS NOT NULL")
    suspend fun countLearned(): Int

    /** FR-E4 桌面小部件：指定起点之后的总数 */
    @Query("SELECT COUNT(*) FROM notifications WHERE timestamp >= :since")
    suspend fun countSince(since: Long): Int

    /** FR-E4 桌面小部件：指定起点之后被过滤（非 kept）的数量 */
    @Query("SELECT COUNT(*) FROM notifications WHERE timestamp >= :since AND result != 'kept'")
    suspend fun countFilteredSince(since: Long): Int

    /** 重置模型：清除所有打分与标注，保留历史内容 */
    @Query("UPDATE notifications SET score = 0, marked = NULL")
    suspend fun resetAllScores()
}

data class IdCategory(val id: Long, val category: String?)

data class ResultCount(val result: String, val cnt: Int)

data class PackageCount(val packageName: String, val cnt: Int)
data class DailyRaw(val timestamp: Long, val result: String)
data class VisibleSummary(val total: Int, val kept: Int, val learned: Int)

@Dao
interface RuleDao {
    @Query("SELECT * FROM rules ORDER BY priority DESC, id ASC")
    fun observeAll(): Flow<List<FilterRule>>

    @Query("SELECT * FROM rules WHERE enabled = 1 ORDER BY priority DESC, id ASC")
    suspend fun enabledRules(): List<FilterRule>

    @Query("SELECT * FROM rules WHERE id = :id")
    suspend fun getById(id: Long): FilterRule?

    @Query("SELECT COUNT(*) FROM rules")
    suspend fun countAll(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(rule: FilterRule): Long

    @Update
    suspend fun update(rule: FilterRule)

    @Delete
    suspend fun delete(rule: FilterRule)

    @Query("DELETE FROM rules")
    suspend fun clearAll()
}

@Dao
interface AiFeedbackDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(feedback: AiFeedback)

    @Query("SELECT COUNT(*) FROM ai_feedback WHERE label = 1")
    suspend fun spamCount(): Int

    @Query("SELECT COUNT(*) FROM ai_feedback WHERE label = 0")
    suspend fun normalCount(): Int

    /** 某 App 被标注为正常(label=0) / 骚扰(label=1) 的次数，用于收纳模式即时放行 */
    @Query("SELECT COUNT(*) FROM ai_feedback WHERE packageName = :pkg AND label = :label")
    suspend fun countByPackage(pkg: String, label: Int): Int

    @Query("SELECT * FROM ai_feedback ORDER BY id DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<AiFeedback>

    /** v1.7.35：学习放行只统计 30 天窗口内的标注，不再永久累积 */
    @Query("SELECT COUNT(*) FROM ai_feedback WHERE packageName = :pkg AND label = :label AND timestamp >= :since")
    suspend fun countByPackageSince(pkg: String, label: Int, since: Long): Int

    /** 该 App 最近一次标注：标骚扰可立即撤销学习放行 */
    @Query("SELECT label FROM ai_feedback WHERE packageName = :pkg ORDER BY id DESC LIMIT 1")
    suspend fun lastLabelForPackage(pkg: String): Int?

    @Query("SELECT MAX(timestamp) FROM ai_feedback WHERE packageName = :pkg")
    suspend fun lastMarkAtForPackage(pkg: String): Long?

    @Query("DELETE FROM ai_feedback")
    suspend fun clearAll()
}
