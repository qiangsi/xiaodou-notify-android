package com.xiaodou.notify.util

import android.app.PendingIntent
import android.os.Parcel
import android.service.notification.StatusBarNotification
import android.util.Base64
import java.util.LinkedHashMap

/**
 * v1.7.28：进程内保存被收纳通知的原始 contentIntent（PendingIntent），供「恢复通知」原样还原。
 *
 * 背景：Android 不允许第三方 App 复活已被 cancel 的原通知，只能以本 App 名义重发一条副本。
 * 旧实现点击只跳原 App 启动页；像「内容下载管理器」这类系统 App 没有 launcher Intent，
 * 于是退化为跳小豆历史页，用户感知为「只响了一声、没恢复」。
 * 在 onNotificationPosted 时把原通知的 PendingIntent 序列化缓存，恢复时 setContentIntent 原样绑定，
 * 点击即可直达原通知的目标（例如下载完成的安装界面），与未被折叠时一致。
 *
 * 纯内存 LRU（上限 300 条），零磁盘 IO、O(1) 淘汰，不影响通知回调性能；
 * 仅存系统 PendingIntent token，不含通知正文。进程重启后恢复旧历史会降级到启动页。
 */
object RestoredIntentStore {

    private const val MAX = 300

    private val cache = object : LinkedHashMap<String, PendingIntent>(MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PendingIntent>?): Boolean = size > MAX
    }

    /** 在拦截链路最前面调用，保存原通知的点击意图 */
    @Synchronized
    fun save(sbn: StatusBarNotification) {
        try {
            val key = sbn.key.ifBlank { return }
            val pi = sbn.notification.contentIntent ?: return
            cache[key] = pi
        } catch (e: Exception) {
            // 绝不影响通知处理主链路
        }
    }

    /** 恢复时读取原点击意图；未命中返回 null */
    @Synchronized
    fun get(sysKey: String?): PendingIntent? {
        if (sysKey.isNullOrBlank()) return null
        return try { cache[sysKey] } catch (e: Exception) { null }
    }
}
