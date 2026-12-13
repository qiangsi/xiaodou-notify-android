package com.xiaodou.notify.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.net.toUri
import com.xiaodou.notify.listener.NotificationMonitorService

/**
 * 判断「通知使用权」是否已授予。
 * v1.7.21：Settings.Secure.getString 是跨进程设置查询，三星/华为上单次可达数十~上百毫秒。
 * 冷启动时 MainActivity.onCreate 与 onResume 各查一次、看门狗也查，改为进程内短缓存。
 * 授权状态只会在「用户去系统设置改动」时变化，而那条路径返回后会显式 invalidate，
 * 因此 2 秒缓存不会造成状态滞后。
 */
@Volatile
private var listenerEnabledCache: Boolean? = null
@Volatile
private var listenerCacheAt = 0L
private const val LISTENER_CACHE_MS = 2_000L

fun isListenerEnabled(context: Context): Boolean {
    val now = System.currentTimeMillis()
    listenerEnabledCache?.let { if (now - listenerCacheAt < LISTENER_CACHE_MS) return it }
    val flat = try {
        Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
    } catch (e: Exception) { null } ?: return false
    val cn = ComponentName(context, NotificationMonitorService::class.java)
    val enabled = flat.split(":").any { ComponentName.unflattenFromString(it) == cn }
    listenerEnabledCache = enabled
    listenerCacheAt = now
    return enabled
}

/** 从系统设置返回、或组件开关切换后调用，强制下次重新查真实权限 */
fun invalidateListenerCache() {
    listenerEnabledCache = null
    listenerCacheAt = 0L
}

fun openListenerSettings(context: Context) {
    val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
}

fun hasPostNotificationPermission(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
    return context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
}
