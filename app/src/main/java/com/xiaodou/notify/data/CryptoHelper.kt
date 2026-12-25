package com.xiaodou.notify.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.xiaodou.notify.XiaodouApp
import com.xiaodou.notify.engine.FallbackMigration
import kotlinx.coroutines.launch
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

    private const val FALLBACK_PREFS = "xiaodou_crypto_fb"
    private const val FALLBACK_KEY = "fb_aes_key"
    private const val FB_PREFIX = "FB:"

    /** 解密失败占位符：仅用于展示，绝不允许被再次加密写回数据库（v1.7.33） */
    const val DECRYPT_FAIL = "[内容已加密，当前无法解密]"

    /** v1.7.33：待回迁状态持久化，避免内存计数重启清零导致「永不回迁 + 假告知」 */
    private const val STATE_PREFS = "xiaodou_crypto_state"
    private const val KEY_FB_PENDING = "fb_pending"

    /** 进程内缓存 Keystore 句柄：避免每次解密都跨进程 Binder，句柄不可导出 */
    @Volatile
    private var cachedKey: SecretKey? = null

    @Volatile
    private var fallbackKeyCache: SecretKey? = null

    @Volatile
    var fallbackCount: Int = 0
        private set

    @Volatile
    var lastError: String = ""
        private set

    private fun stateSp(): android.content.SharedPreferences? = try {
        XiaodouApp.instance.applicationContext.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
    } catch (e: Exception) { null }

    /** 设置页/诊断常驻状态：以持久化标记为准，进程重启后仍然准确 */
    fun fallbackPending(): Boolean = try {
        stateSp()?.getBoolean(KEY_FB_PENDING, false) ?: false
    } catch (e: Exception) { false }

    private fun setFallbackPending(pending: Boolean) {
        try { stateSp()?.edit()?.putBoolean(KEY_FB_PENDING, pending)?.apply() } catch (e: Exception) { }
    }

    private fun getOrCreateKey(): SecretKey {
        cachedKey?.let { return it }
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        // 严格区分「别名不存在」与「别名存在但读取失败」；读取失败绝不能删别名/重建密钥
        val key = if (!ks.containsAlias(ALIAS)) {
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
        } else {
            val existing = try {
                ks.getKey(ALIAS, null) as? SecretKey
            } catch (e: Exception) {
                throw IllegalStateException("Keystore 密钥读取失败（未删除别名）: ${e.javaClass.simpleName}", e)
            }
            existing ?: throw IllegalStateException("Keystore 别名存在但密钥为空（未删除别名）")
        }
        cachedKey = key
        return key
    }

    /** Keystore 彻底不可用时的兜底密钥（应用私有 SP），密文统一加 FB: 前缀 */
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

    /** 返回 Base64(IV + 密文)；加密失败抛异常，由调用方拒绝落库，绝不落明文 */
    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION)
        var useFallback = false
        try {
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        } catch (e: Exception) {
            cachedKey = null
            try {
                cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            } catch (e2: Exception) {
                cachedKey = null
                try {
                    cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
                } catch (e3: Exception) {
                    fallbackCount++
                    lastError = "Keystore 不可用：${e3.javaClass.simpleName}"
                    android.util.Log.w("XiaodouCrypto", "keystore unavailable, fallback local key: ${e3.javaClass.simpleName}")
                    // v1.7.33：持久化待回迁标记，重启后仍能触发回迁与显眼告知
                    setFallbackPending(true)
                    try {
                        com.xiaodou.notify.util.DiagnosticProbe.onBackgroundError(
                            "加密已降级本地兜底密钥（Keystore: ${e3.javaClass.simpleName}）"
                        )
                    } catch (ignored: Exception) { }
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

    /** 兼容旧版本 PLAIN: 明文数据；新数据绝不会产生该前缀 */
    fun decrypt(cipherText: String): String {
        if (cipherText.isEmpty()) return ""
        if (cipherText.startsWith("PLAIN:")) return cipherText.removePrefix("PLAIN:")
        val isFallback = cipherText.startsWith(FB_PREFIX)
        return try {
            val raw = Base64.decode(cipherText.removePrefix(FB_PREFIX), Base64.NO_WRAP)
            if (raw.size <= IV_LEN) return DECRYPT_FAIL
            val iv = raw.copyOfRange(0, IV_LEN)
            val ct = raw.copyOfRange(IV_LEN, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val key = if (isFallback) getOrCreateFallbackKey() else getOrCreateKey()
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            DECRYPT_FAIL
        }
    }

    /** 设置页常驻状态：以持久化标记为准，不再用内存计数 */
    val isFallbackActive: Boolean get() = fallbackPending()

    /**
     * v1.7.33：Keystore 恢复后把 FB: 密文回迁到 Keystore 密文（v1.7.32 实现会毁数据，本版重写）。
     *
     * 安全约束：
     *  1) 以库中真实 FB: 行数判定，不依赖内存计数（重启清零会永不回迁 + 假告知）；
     *  2) 按 id 游标分批，绝不用 LIMIT/OFFSET 边改边翻页导致跳过整批；
     *  3) 解密失败/拿到占位符一律跳过该行并原样保留，绝不把占位符加密写回；
     *  4) 单条 update 异常被记录、不再无条件吞掉并推进完成状态；
     *  5) 只有全部成功且复查库中 FB: 行归零才清除待回迁状态；
     *  6) 兜底密钥【永不删除】——收纳盒、恢复令牌等库外 FB: 密文仍需它解密，删了就变砖。
     */
    fun migrateFallbackIfNeeded(app: XiaodouApp) {
        app.appScope.launch {
            val dao = app.database.notificationDao()
            val fbRows = try { dao.countFallbackEncrypted() } catch (e: Exception) { -1 }
            if (fbRows == 0) {
                if (fallbackPending()) setFallbackPending(false)
                return@launch
            }
            if (fbRows < 0) return@launch   // 查不动就什么都不做，绝不推进状态
            // v1.7.34：只要库里有 FB 行就持久化待回迁标记，覆盖从 v1.0.33 升级、
            // 标记从未写过的用户；回迁部分失败时设置页不再谎称「Keystore 正常」。
            if (FallbackMigration.shouldSetPending(fbRows)) setFallbackPending(true)
            // 自检：Keystore 真的可用才回迁
            val probe = try { encrypt("migrate-check-${System.currentTimeMillis()}") }
            catch (e: Exception) { return@launch }
            if (probe.startsWith(FB_PREFIX)) return@launch

            var failures = 0
            var lastId = 0L
            val chunk = 200
            try {
                while (true) {
                    val batch = dao.queryFallbackEncryptedAfter(lastId, chunk)
                    if (batch.isEmpty()) break
                    for (row in batch) {
                        lastId = row.id
                        try {
                            // v1.7.34：判定逻辑抽到纯 Kotlin 的 FallbackMigration，配 JVM 单测
                            val decision = FallbackMigration.decide(
                                FallbackMigration.Row(row.id, row.titleEnc, row.textEnc, row.bigTextEnc),
                                ::decrypt, ::encrypt
                            )
                            when (decision) {
                                is FallbackMigration.Outcome.Write -> dao.update(
                                    row.copy(
                                        titleEnc = decision.update.titleEnc,
                                        textEnc = decision.update.textEnc,
                                        bigTextEnc = decision.update.bigTextEnc
                                    )
                                )
                                is FallbackMigration.Outcome.Skip -> {
                                    failures++   // 原样保留，下次启动再试，绝不写回占位符
                                }
                                is FallbackMigration.Outcome.Abort -> {
                                    com.xiaodou.notify.util.DiagnosticProbe.onBackgroundError(
                                        "密文回迁中止：Keystore 再次降级，兜底密钥保留"
                                    )
                                    return@launch
                                }
                            }
                        } catch (ex: Exception) {
                            failures++
                            lastError = "回迁单行失败: ${ex.javaClass.simpleName}"
                        }
                    }
                    // 游标只按本批最大 id 前进，绝不按写回行数偏移导致跳批
                    val (cursor, more) = FallbackMigration.nextCursor(
                        batch.map { FallbackMigration.Row(it.id, it.titleEnc, it.textEnc, it.bigTextEnc) }, chunk
                    )
                    lastId = cursor
                    if (!more) break
                }
                val left = dao.countFallbackEncrypted()
                if (FallbackMigration.shouldClearPending(left, failures)) {
                    setFallbackPending(false)
                } else {
                    setFallbackPending(true)
                    com.xiaodou.notify.util.DiagnosticProbe.onBackgroundError(
                        "密文回迁未全成：剩余 $left 行、失败 $failures 行；兜底密钥保留，下次启动继续"
                    )
                }
            } catch (e: Exception) {
                setFallbackPending(true)
                com.xiaodou.notify.util.DiagnosticProbe.onBackgroundError(
                    "密文回迁中止: ${e.javaClass.simpleName}；兜底密钥保留"
                )
            }
        }
    }

    /** 诊断报告用：现场加解密自检，返回可读结论（不含密钥内容） */
    fun selfTest(): String = try {
        val token = "md-selftest-${System.currentTimeMillis()}"
        val enc = encrypt(token)
        val dec = decrypt(enc)
        val mode = if (enc.startsWith(FB_PREFIX)) "降级本地密钥（Keystore 不可用）" else "Android Keystore 正常"
        if (dec == token) {
            "$mode ✅；降级次数=$fallbackCount；待回迁=${fallbackPending()}；最近错误=${lastError.ifBlank { "无" }}"
        } else {
            "自检异常（解密结果不一致）❌；降级次数=$fallbackCount；最近错误=$lastError"
        }
    } catch (e: Exception) {
        "自检失败 ❌ ${e.javaClass.simpleName}: ${e.message ?: ""}；降级次数=$fallbackCount；最近错误=$lastError"
    }
}
