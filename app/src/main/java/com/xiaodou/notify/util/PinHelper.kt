package com.xiaodou.notify.util

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * 应用锁 PIN / 安全问题答案哈希工具（v1.7.32 加固）。
 *
 * 只保存「随机盐 + PBKDF2WithHmacSHA256(120000 轮, 256bit)」，不保存明文。
 * 每次设置密码都更换新盐；兼容 v1.4~v1.7 旧 SHA-256 哈希并在首次验证成功时自动升级。
 * 失败限流与指数退避由 [AppLockRateLimiter] 负责，不在此纯工具类中。
 */
object PinHelper {

    private const val ITERATIONS = 120_000
    private const val KEY_BITS = 256

    fun isValidFormat(pin: String): Boolean =
        pin.length in 4..6 && pin.all { it.isDigit() }

    fun newSalt(): String {
        val buf = ByteArray(16)
        SecureRandom().nextBytes(buf)
        return buf.joinToString("") { "%02x".format(it) }
    }

    /** PBKDF2 慢哈希（用于新设密码与升级） */
    fun hash(secret: String, salt: String): String {
        val spec = PBEKeySpec(
            secret.toCharArray(), salt.toByteArray(Charsets.UTF_8), ITERATIONS, KEY_BITS
        )
        return try {
            val skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            skf.generateSecret(spec).encoded.joinToString("") { "%02x".format(it) }
        } finally {
            spec.clearPassword()
        }
    }

    /** 旧版单轮 SHA-256（仅用于兼容旧密码升级，不用于新设） */
    private fun legacyHash(secret: String, salt: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest((salt + secret).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    /** 常数时间比较，避免时序侧信道 */
    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }

    /** 验证任意密钥（PIN 或归一化安全答案），旧哈希命中时自动升级为 PBKDF2 + 新盐 */
    fun verifySecret(stored: String, salt: String, secret: String): Pair<Boolean, Boolean> {
        if (stored.isBlank() || salt.isBlank()) return false to false
        if (constantTimeEquals(hash(secret, salt), stored)) return true to false
        if (constantTimeEquals(legacyHash(secret, salt), stored)) return true to true
        return false to false
    }

    fun hasPin(prefs: Prefs): Boolean =
        prefs.appLockPinHash.isNotBlank() && prefs.appLockPinSalt.isNotBlank()

    fun setPin(prefs: Prefs, pin: String) {
        // 每次设密换盐，避免旧盐复用导致彩虹表/跨密码关联
        prefs.appLockPinSalt = newSalt()
        prefs.appLockPinHash = hash(pin, prefs.appLockPinSalt)
    }

    fun verify(prefs: Prefs, pin: String): Boolean {
        if (!hasPin(prefs)) return false
        val (ok, legacy) = verifySecret(prefs.appLockPinHash, prefs.appLockPinSalt, pin)
        if (ok && legacy) {
            prefs.appLockPinSalt = newSalt()
            prefs.appLockPinHash = hash(pin, prefs.appLockPinSalt)
        }
        return ok
    }
}
