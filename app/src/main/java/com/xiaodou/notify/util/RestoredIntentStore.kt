package com.xiaodou.notify.util

import android.app.PendingIntent
import android.content.Context
import android.os.Parcel
import android.service.notification.StatusBarNotification
import android.util.Base64
import com.xiaodou.notify.XiaodouApp
import com.xiaodou.notify.data.CryptoHelper
import java.util.LinkedHashMap
import java.util.concurrent.Executors

/**
 * v1.7.29：保存被收纳通知的原始 contentIntent（PendingIntent），供「恢复通知」原样还原。
 *
 * v1.7.28 是纯内存 LRU，进程一重启或恢复的是旧历史就必然 miss，点击退化成小豆历史页，
 * 用户感知为「提示已恢复，其实没恢复」。本版改为【内存 LRU + 加密持久化】双层：
 *  - 内存命中 O(1)，不影响通知回调性能；
 *  - 序列化 PendingIntent（Binder token）后经 CryptoHelper 加密落 SharedPreferences，
 *    App 重启后仍能还原原通知的点击目标（例如下载完成的安装页、聊天会话页）。
 *  - 纯内存 token，不含通知正文；磁盘内容同样加密，绝不明文落盘。
 *
 * 上限 300 条，磁盘按 LRU 同步淘汰；序列化在单线程 IO 上执行，绝不阻塞 onNotificationPosted。
 */
object RestoredIntentStore {

    private const val MAX = 300
    private const val PREF_NAME = "restored_intent_store"
    private const val KEY_PREFIX = "pi_"

    private val cache = object : LinkedHashMap<String, PendingIntent>(MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PendingIntent>?): Boolean = size > MAX
    }

    /** 记录磁盘上的 LRU 顺序，用于淘汰时精确删除最旧的一条 */
    private val order = ArrayList<String>(MAX)

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "restored-intent-store").apply { isDaemon = true }
    }

    private fun prefs(): android.content.SharedPreferences? = try {
        XiaodouApp.instance.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    } catch (e: Exception) {
        null
    }

    /** 在拦截链路最前面调用，保存原通知的点击意图 */
    @Synchronized
    fun save(sbn: StatusBarNotification) {
        try {
            val key = sbn.key.ifBlank { return }
            val pi = sbn.notification.contentIntent ?: return
            cache[key] = pi
            touchOrder(key)
            val snapshot = pi
            io.execute { persist(key, snapshot) }
        } catch (e: Exception) {
            // 绝不影响通知处理主链路
        }
    }

    /** v1.7.34：只探查令牌是否存在，绝不消费（already_in_bar 判定用） */
    @Synchronized
    fun peek(sysKey: String?): Boolean {
        if (sysKey.isNullOrBlank()) return false
        if (cache.containsKey(sysKey)) return true
        val enc = prefs()?.getString(KEY_PREFIX + sysKey, null) ?: return false
        return decode(enc) != null
    }

    /** 恢复时读取原点击意图；未命中返回 null。命中后即删除令牌，避免长期驻留。 */
    @Synchronized
    fun get(sysKey: String?): PendingIntent? {
        if (sysKey.isNullOrBlank()) return null
        val pi = cache[sysKey] ?: run {
            val enc = prefs()?.getString(KEY_PREFIX + sysKey, null) ?: return null
            val decoded = decode(enc) ?: return null
            cache[sysKey] = decoded
            touchOrder(sysKey)
            decoded
        }
        remove(sysKey)
        return pi
    }

    /** 删除单条缓存（恢复后或清空数据时调用） */
    @Synchronized
    fun remove(sysKey: String?) {
        if (sysKey.isNullOrBlank()) return
        cache.remove(sysKey)
        order.remove(sysKey)
        try { prefs()?.edit()?.remove(KEY_PREFIX + sysKey)?.apply() } catch (e: Exception) { }
    }

    /** v1.7.32：清空数据时一并清除令牌缓存 */
    @Synchronized
    fun clear(ctx: Context) {
        cache.clear()
        order.clear()
        try {
            ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().clear().apply()
        } catch (e: Exception) { }
    }

    /** 诊断用：当前内存 + 磁盘缓存命中情况 */
    @Synchronized
    fun size(): Int = maxOf(cache.size, order.size)

    private fun touchOrder(key: String) {
        order.remove(key)
        order.add(key)
        while (order.size > MAX) {
            val oldest = order.removeAt(0)
            if (!cache.containsKey(oldest)) {
                try { prefs()?.edit()?.remove(KEY_PREFIX + oldest)?.apply() } catch (e: Exception) { }
            }
        }
    }

    private fun persist(key: String, pi: PendingIntent) {
        try {
            val parcel = Parcel.obtain()
            val b64 = try {
                pi.writeToParcel(parcel, 0)
                Base64.encodeToString(parcel.marshall(), Base64.NO_WRAP)
            } finally {
                parcel.recycle()
            }
            val enc = CryptoHelper.encrypt(b64)
            prefs()?.edit()?.putString(KEY_PREFIX + key, enc)?.apply()
        } catch (e: Exception) {
            // PendingIntent 不可序列化 / Keystore 异常时静默降级，不影响主链路
        }
    }

    private fun decode(enc: String): PendingIntent? {
        return try {
            val bytes = Base64.decode(CryptoHelper.decrypt(enc), Base64.NO_WRAP)
            val parcel = Parcel.obtain()
            try {
                parcel.unmarshall(bytes, 0, bytes.size)
                parcel.setDataPosition(0)
                @Suppress("DEPRECATION")
                PendingIntent.CREATOR.createFromParcel(parcel)
            } finally {
                parcel.recycle()
            }
        } catch (e: Exception) {
            null
        }
    }
}
