package com.xiaodou.notify.util

/**
 * v1.7.32：应用锁 PIN / 安全问题答案失败限流与指数退避。
 * 失败计数与锁定截止时刻持久化，改密码/重启进程都无法绕过；成功验证后清零。
 */
object AppLockRateLimiter {

    private const val BASE_DELAY_MS = 1_000L
    private const val MAX_DELAY_MS = 60_000L
    private const val FAILS_BEFORE_BACKOFF = 3

    fun isLocked(prefs: Prefs, now: Long = System.currentTimeMillis()): Boolean =
        now < prefs.pinLockedUntil

    fun remainingMs(prefs: Prefs, now: Long = System.currentTimeMillis()): Long =
        (prefs.pinLockedUntil - now).coerceAtLeast(0L)

    fun onFail(prefs: Prefs, now: Long = System.currentTimeMillis()) {
        val n = prefs.pinFailCount + 1
        prefs.pinFailCount = n
        if (n >= FAILS_BEFORE_BACKOFF) {
            val shift = (n - FAILS_BEFORE_BACKOFF).coerceIn(0, 6)
            val delay = (BASE_DELAY_MS shl shift).coerceAtMost(MAX_DELAY_MS)
            prefs.pinLockedUntil = now + delay
        }
    }

    fun onSuccess(prefs: Prefs) {
        prefs.pinFailCount = 0
        prefs.pinLockedUntil = 0L
    }
}
