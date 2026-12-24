package com.xiaodou.notify.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.xiaodou.notify.XiaodouApp
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 基于 Android Keystore 的 AES-256-GCM 本地加密工具。
 * 密钥由系统 Keystore 保管，不可导出；满足 PRD「本地加密存储、数据不出设备」。
 */
object CryptoHelper {

    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "xiaodou_aes_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    /** v1.7.25：Keystore 彻底不可用时的最后兜底密钥（应用私有 SP，仍为 AES-GCM 密文落库，绝不明文） */
    private const val FALLBACK_PREFS = "xiaodou_crypto_fb"
    private const val FALLBACK_KEY = "fb_aes_key"
    private const val FB_PREFIX = "FB:"

    /**
     * v1.7.23：缓存 Keystore 密钥句柄。
     * 旧实现每次 decrypt/encrypt 都走 KeyStore.getInstance + load(null) + getKey，
     * 这是两次跨进程 Binder 调用。首次加载 5000 条历史 = 1 万次解密 = 1 万次
     * Binder 往返，即使有明文缓存，冷启动后的第一次全量预解密也曾把主线程外
     * 的 Default 线程池打满，间接拖慢滚动。SecretKey 只是 Keystore 里的不可导出
     * 句柄，进程内缓存安全；并发下重复初始化无害（benign race），故用 volatile
     * 而非 synchronized，避免把多线程解密串行化。
     */
    @Volatile
    private var cachedKey: SecretKey? = null

    @Volatile
    private var fallbackKeyCache: SecretKey? = null

    /** 诊断用：Keystore 降级到兜底密钥的次数与最近一次错误 */
    @Volatile
    var fallbackCount: Int = 0
        private set

    @Volatile
    var lastError: String = ""
        private set

    private fun getOrCreateKey(): SecretKey {
        cachedKey?.let { return it }
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        val existing = try { ks.getKey(ALIAS, null) as? SecretKey } catch (e: Exception) { null }
        val key = existing ?: run {
            val spec = KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
            kg.init(spec)
            kg.generateKey()
        }
        cachedKey = key
        return key
    }

    /**
     * 仅当 Android Keystore 彻底不可用（句柄失效 → 重载 → 删除别名重建均失败）时启用。
     * 密钥随机生成并保存在应用私有 SharedPreferences，数据库里仍是 AES-GCM 密文，
     * 不落明文、不出设备；代价是安全等级低于硬件 Keystore，但换来「历史不断、拦截不瞎」。
     * 密文统一加 FB: 前缀，以免与 Keystore 密文混淆。
     */
    private fun getOrCreateFallbackKey(): SecretKey {
        fallbackKeyCache?.let { return it }
        val ctx = try { XiaodouApp.instance.applicationContext }
        catch (e: Exception) { throw IllegalStateException("no app context for fallback key") }
        val sp = ctx.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE)
        val b64 = sp.getString(FALLBACK_KEY, null)
        val key: SecretKey = if (!b64.isNullOrBlank()) {
            SecretKeySpec(Base64.decode(b64, Base64.NO_WRAP), "AES")
        } else {
            val kg = KeyGenerator.getInstance("AES")
            kg.init(256)
            val k = kg.generateKey()
            sp.edit().putString(FALLBACK_KEY, Base64.encodeToString(k.encoded, Base64.NO_WRAP)).apply()
            k
        }
        fallbackKeyCache = key
        return key
    }

    /**
     * 返回 Base64(IV + 密文)，降级密钥时加 FB: 前缀。
     * 加密失败抛异常，由调用方拒绝落库，绝不以明文形式写入数据库（隐私红线 FR-P1）。
     */
    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION)
        var useFallback = false
        try {
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        } catch (e: Exception) {
            // v1.7.24：密钥句柄失效自愈。系统升级/锁屏凭证变更后 Android Keystore
            // 可能让已缓存的 SecretKey 句柄失效；先清缓存重载，仍失败则删除失效别名重建。
            cachedKey = null
            try {
                cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            } catch (e2: Exception) {
                android.util.Log.w("XiaodouCrypto", "encrypt key invalidated, recreating: ${e2.javaClass.simpleName}")
                try {
                    KeyStore.getInstance(KEYSTORE).apply { load(null); deleteEntry(ALIAS) }
                } catch (_: Exception) { }
                cachedKey = null
                try {
                    cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
                } catch (e3: Exception) {
                    // v1.7.25：Keystore 彻底不可用（部分 ROM / 锁屏凭证异常会持续失败）。
                    // 旧实现每次 encrypt 都抛异常，而 onNotificationPosted 对加密失败直接
                    // return@launch —— 既不落库（历史页 0 条）也不执行任何过滤（营销短信照常弹）。
                    // 降级到设备本地随机密钥继续加密落库，保证核心功能不断。
                    fallbackCount++
                    lastError = "Keystore 不可用：${e3.javaClass.simpleName}"
                    android.util.Log.w("XiaodouCrypto", "keystore unavailable, fallback local key: ${e3.javaClass.simpleName}")
                    useFallback = true
                    cipher.init(Cipher.ENCRYPT_MODE, getOrCreateFallbackKey())
                }
            }
        }
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val out = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, out, 0, iv.size)
        System.arraycopy(ct, 0, out, iv.size, ct.size)
        val encoded = Base64.encodeToString(out, Base64.NO_WRAP)
        return if (useFallback) FB_PREFIX + encoded else encoded
    }

    /** 兼容旧版本可能存在的 PLAIN: 明文数据；新数据绝不会产生该前缀 */
    fun decrypt(cipherText: String): String {
        if (cipherText.isEmpty()) return ""
        if (cipherText.startsWith("PLAIN:")) return cipherText.removePrefix("PLAIN:")
        val isFallback = cipherText.startsWith(FB_PREFIX)
        return try {
            val raw = Base64.decode(cipherText.removePrefix(FB_PREFIX), Base64.NO_WRAP)
            if (raw.size <= IV_LEN) return "[内容已加密，当前无法解密]"
            val iv = raw.copyOfRange(0, IV_LEN)
            val ct = raw.copyOfRange(IV_LEN, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val key = if (isFallback) getOrCreateFallbackKey() else getOrCreateKey()
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            "[内容已加密，当前无法解密]"
        }
    }

    /** 诊断报告用：现场加解密自检，返回可读结论（不含密钥内容） */
    fun selfTest(): String = try {
        val token = "md-selftest-${System.currentTimeMillis()}"
        val enc = encrypt(token)
        val dec = decrypt(enc)
        val mode = if (enc.startsWith(FB_PREFIX)) "降级本地密钥（Keystore 不可用）" else "Android Keystore 正常"
        if (dec == token) {
            "$mode ✅；降级次数=$fallbackCount；最近错误=${lastError.ifBlank { "无" }}"
        } else {
            "自检异常（解密结果不一致）❌；降级次数=$fallbackCount；最近错误=$lastError"
        }
    } catch (e: Exception) {
        "自检失败 ❌ ${e.javaClass.simpleName}: ${e.message ?: ""}；降级次数=$fallbackCount；最近错误=$lastError"
    }
}
