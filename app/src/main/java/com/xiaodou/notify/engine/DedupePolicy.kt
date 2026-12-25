package com.xiaodou.notify.engine

/**
 * v1.7.36：同 key 通知的入库决策（纯 Kotlin，JVM 可单测）。
 *
 * 回归背景：v1.7.35 用 `findIdForRemoved(key, pkg, postTime)`（SQL 为 `sysKey = :key OR (...)`）
 * 做去重，历史里只要存在同 key 记录就跳过——复用固定通知 id 的 App（IM/下载/音乐/天气等），
 * 后续通知在历史保留期内永不落库、永不过滤。
 *
 * 现约定：只有「同 key + 同 postTime」才是同一条通知的重复回调（跳过）；
 * 同 key 但 postTime 变化 → 原地更新旧记录并重新走完整过滤；其余新增。
 */
object DedupePolicy {

    enum class Action { SKIP_DUPLICATE, UPDATE_EXISTING, INSERT_NEW }

    fun decide(sameKeySamePostTime: Boolean, sameKeyExists: Boolean): Action = when {
        sameKeySamePostTime -> Action.SKIP_DUPLICATE
        sameKeyExists -> Action.UPDATE_EXISTING
        else -> Action.INSERT_NEW
    }
}
