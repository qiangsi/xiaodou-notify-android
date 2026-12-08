package com.xiaodou.notify.util

import com.xiaodou.notify.data.CryptoHelper
import com.xiaodou.notify.data.NotificationEntity
import java.util.concurrent.ConcurrentHashMap

/**
 * 通知正文解密缓存。
 *
 * 背景：标题/正文用 Android Keystore 的 AES-GCM 加密，每次 decrypt 都要走
 * KeyStore.load + getKey（跨进程 binder），是列表滚动与历史搜索里最贵的一步。
 * 密文一旦落库不再变化，按通知 id 缓存明文是安全的（更新只动
 * marked / score / filterReason / result，不动密文）。
 *
 * v1.7.20 修复「又开始卡了」：旧实现到达 4000 条就整体 clear()，而免费版
 * 历史上限 5000 条、Pro 可到 50000 条。数据一过 4000，缓存就退化成
 *「每读一条清一次」，滚动时每个 item 都要重新解密两次 Keystore 调用，
 * 主线程直接掉帧。改为按 id（≈落库先后）分批淘汰最旧的一批，不再全清；
 * 上限提到 6000 覆盖免费版全部历史。明文预解密也已移到后台线程
 *（见 NotificationAdapter.group），主线程 onBind 只读明文。
 */
object DecryptCache {

    private const val MAX_ENTRIES = 6000
    private val cache = ConcurrentHashMap<Long, Pair<String, String>>()

    fun plain(entity: NotificationEntity): Pair<String, String> {
        cache[entity.id]?.let { return it }
        // 解密较慢，放在缓存写回之前；并发下重复解密只损失一点性能，不影响正确性
        val value = CryptoHelper.decrypt(entity.titleEnc) to CryptoHelper.decrypt(entity.textEnc)
        if (cache.size >= MAX_ENTRIES) {
            // 只淘汰最旧的一批（id 最小 ≈ 最早落库），避免整体清空导致
            // 历史超过上限后，滑动时反复触发全量解密风暴。
            cache.keys.sorted().take(MAX_ENTRIES / 4).forEach { cache.remove(it) }
        }
        cache[entity.id] = value
        return value
    }

    /** 通知被删除或清空数据时调用，避免 id 复用读到旧明文（id 自增，实际不会复用） */
    fun remove(id: Long) {
        cache.remove(id)
    }

    fun clear() {
        cache.clear()
    }
}
