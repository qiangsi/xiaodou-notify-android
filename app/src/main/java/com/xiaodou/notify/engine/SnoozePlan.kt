package com.xiaodou.notify.engine

/**
 * v1.7.36：推迟提醒持久化的纯逻辑（无 Android 依赖，JVM 可单测）。
 * 格式："id:dueAt,id:dueAt"；进程被杀/重启后据此重新下发 AlarmManager 闹钟。
 */
object SnoozePlan {

    data class Entry(val id: Long, val dueAt: Long)

    fun parse(raw: String?): List<Entry> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(",").mapNotNull { part ->
            val i = part.indexOf(':')
            if (i <= 0) return@mapNotNull null
            val id = part.substring(0, i).toLongOrNull() ?: return@mapNotNull null
            val due = part.substring(i + 1).toLongOrNull() ?: return@mapNotNull null
            if (id > 0 && due > 0) Entry(id, due) else null
        }.distinctBy { it.id }
    }

    fun serialize(entries: List<Entry>): String =
        entries.sortedBy { it.id }.joinToString(",") { "${it.id}:${it.dueAt}" }

    fun upsert(raw: String?, id: Long, dueAt: Long): String {
        val map = parse(raw).associateBy { it.id }.toMutableMap()
        map[id] = Entry(id, dueAt.coerceAtLeast(1L))
        return serialize(map.values.toList())
    }

    fun remove(raw: String?, id: Long): String =
        serialize(parse(raw).filter { it.id != id })

    fun find(raw: String?, id: Long): Entry? = parse(raw).firstOrNull { it.id == id }
}
