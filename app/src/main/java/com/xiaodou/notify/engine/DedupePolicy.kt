package com.xiaodou.notify.engine

/**
 * v1.7.36：同 key 通知的入库决策（纯 Kotlin，JVM 可单测）。
 *
 * 回归背景：v1.7.35 用 `findIdForRemoved(key, pkg, postTime)`（SQL 为 `sysKey = :key OR (...)`）
 * 做去重，历史里只要存在同 key 记录就跳过——复用固定通知 id 的 App（IM/下载/音乐/天气等），
 * 后续通知在历史保留期内永不落库、永不过滤。
 *
 * v1.7.37：同 key + 同 postTime 仍不够——App 原地刷新通知（如进度、消息条数、倒计时）时
 * postTime 往往不变、标题/正文已换。跳过必须同时满足「同 key + 同 postTime + 内容一致」；
 * 内容变了同样走更新并重新过滤，不能把新内容当重复回调丢掉。
 */
object DedupePolicy {

    enum class Action { SKIP_DUPLICATE, UPDATE_EXISTING, INSERT_NEW }

    fun decide(sameKeySamePostTime: Boolean, sameContent: Boolean, sameKeyExists: Boolean): Action = when {
        sameKeySamePostTime && sameContent -> Action.SKIP_DUPLICATE
        sameKeySamePostTime || sameKeyExists -> Action.UPDATE_EXISTING
        else -> Action.INSERT_NEW
    }

    /** 解密后的标题/正文是否与库中记录一致；任一项变化都视为新内容 */
    fun contentEquals(storedTitle: String, storedText: String, title: String, text: String): Boolean =
        storedTitle == title && storedText == text
}
