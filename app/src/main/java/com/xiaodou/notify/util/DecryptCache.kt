package com.xiaodou.notify.util

import com.xiaodou.notify.data.CryptoHelper
import com.xiaodou.notify.data.NotificationEntity

/**
 * 通知正文解密缓存。
 *
 * 背景：标题/正文用 Android Keystore 的 AES-GCM 加密，每次 decrypt 都要走
 * KeyStore.load + getKey（跨进程 binder），是列表滚动与历史搜索里最贵的一步。
 * 密文一旦落库不再变化，按通知 id 缓存明文是安全的（更新只动
 * marked / score / filterReason / result，不动密文）。
 *
 * v1.7.20：到达 4000 条就整体 clear()，超过 4000 后退化为「每读一条清一次」，
 * 改为分批淘汰最旧一批，上限提到 6000。
 *
 * v1.7.26 关键修复（历史页 0 条的真正元凶）：
 * 旧实现在 cache.size >= 6000 后，每插入一条都执行 cache.keys.sorted().take(1500)，
 * 而库内已有 25068 条历史时，一次全表预解密会触发约 19000 次「6000 个 key 排序」，
 * 单次 applyList 耗时可达数分钟；与此同时每条通知写库都会让 Room Flow 重发，
 * collectLatest 不断取消旧重算，结果历史页永远等不到一次完整渲染，显示 0 条。
 * 现改为 LinkedHashMap(FIFO) 的 O(1) 淘汰，全表解密从「分钟级」降到「秒级」，
 * 不再出现缓存淘汰自身的二次爆炸；上限提到 8000 以覆盖常见历史窗口。
 */
object DecryptCache {

    private const val MAX_ENTRIES = 8000

    /** accessOrder=false：按插入顺序 FIFO，removeEldestEntry 为 O(1)，无需排序 */
    private val cache = object : LinkedHashMap<Long, Pair<String, String>>(1024, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Pair<String, String>>?): Boolean =
            size > MAX_ENTRIES
    }

    @Synchronized
    fun plain(entity: NotificationEntity): Pair<String, String> {
        cache[entity.id]?.let { return it }
        val value = CryptoHelper.decrypt(entity.titleEnc) to CryptoHelper.decrypt(entity.textEnc)
        cache[entity.id] = value
        return value
    }

    /** 通知被删除或清空数据时调用，避免 id 复用读到旧明文（id 自增，实际不会复用） */
    @Synchronized
    fun remove(id: Long) {
        cache.remove(id)
    }

    @Synchronized
    fun clear() {
        cache.clear()
    }
}
