package com.xiaodou.notify.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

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
     * 返回 Base64(IV + 密文)。加密失败抛异常，由调用方拒绝落库，
     * 绝不以明文形式写入数据库（隐私红线 FR-P1）。
     */
    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        } catch (e: Exception) {
            // v1.7.24：密钥句柄失效自愈。系统升级/锁屏凭证变更后 Android Keystore
            // 可能让已缓存的 SecretKey 句柄失效；旧实现会每次 encrypt 都抛异常，
            // 而 onNotificationPosted 对加密失败直接 return@launch —— 既不落库
            // （历史页空）也不执行任何过滤（营销短信照常弹出）。
            // 先清缓存重载，仍失败则删除失效别名重建密钥，保证新通知能继续记录与拦截。
            cachedKey = null
            try {
                cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            } catch (e2: Exception) {
                android.util.Log.w("XiaodouCrypto", "encrypt key invalidated, recreating: ${e2.javaClass.simpleName}")
                try {
                    KeyStore.getInstance(KEYSTORE).apply { load(null); deleteEntry(ALIAS) }
                } catch (_: Exception) { }
                cachedKey = null
                cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            }
        }
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val out = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, out, 0, iv.size)
        System.arraycopy(ct, 0, out, iv.size, ct.size)
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    /** 兼容旧版本可能存在的 PLAIN: 明文数据；新数据绝不会产生该前缀 */
    fun decrypt(cipherText: String): String {
        if (cipherText.isEmpty()) return ""
        if (cipherText.startsWith("PLAIN:")) return cipherText.removePrefix("PLAIN:")
        return try {
            val raw = Base64.decode(cipherText, Base64.NO_WRAP)
            val iv = raw.copyOfRange(0, IV_LEN)
            val ct = raw.copyOfRange(IV_LEN, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            "[内容已加密，当前无法解密]"
        }
    }
}
