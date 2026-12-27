package me.insitu.files.core.data.crypto

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.util.Arrays
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 密钥库读取结果。Found 持有明文 CharArray 所有权，调用方用完必须立即 Arrays.fill(chars, '\u0000')。
 */
sealed interface SecretReadResult {
    data class Found(val keyPlaintext: CharArray) : SecretReadResult {
        override fun equals(other: Any?): Boolean = this === other
        override fun hashCode(): Int = System.identityHashCode(this)
    }

    data object Missing : SecretReadResult

    data class NeedsReentry(val reason: String) : SecretReadResult
}

/**
 * BYOK API Key 加密存取契约（与 docs/03 §5.4.2 语义一致，落在 :core-data 内部供 :core-ai / :app 绑定）。
 */
interface KeyStoreVault {
    suspend fun saveProviderKey(providerId: String, plaintextKey: CharArray): Boolean
    suspend fun readProviderKey(providerId: String): SecretReadResult
    suspend fun hasActiveKey(providerId: String): Boolean
    suspend fun deleteProviderKey(providerId: String)
    suspend fun clearAllKeys()
}

/** 仅存密文与元数据的键值存储抽象，便于 JVM 单测注入内存实现。 */
interface KeyValueStore {
    fun getString(key: String): String?
    fun getLong(key: String, defaultValue: Long): Long
    fun putString(key: String, value: String)
    fun putLong(key: String, value: Long)
    fun remove(key: String)
    fun clear()
}

/** AES-256-GCM 引擎抽象：返回/消费 `12 字节 IV || 密文 || 128-bit GCM tag`。 */
interface AesGcmEngine {
    @Throws(GeneralSecurityException::class)
    fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray

    @Throws(GeneralSecurityException::class)
    fun decrypt(sealed: ByteArray, aad: ByteArray): ByteArray
}

/** Android 私有 SharedPreferences 实现；首次获取 prefs 及所有读写均延迟到 Dispatchers.IO 上。 */
internal class SharedPrefsKeyValueStore(
    private val context: Context
) : KeyValueStore {
    private val prefs: SharedPreferences by lazy {
        context.getSharedPreferences(KeyStoreVaultImpl.PREF_FILE_NAME, Context.MODE_PRIVATE)
    }
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun getLong(key: String, defaultValue: Long): Long = prefs.getLong(key, defaultValue)
    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).commit()
    }
    override fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).commit()
    }
    override fun remove(key: String) {
        prefs.edit().remove(key).commit()
    }
    override fun clear() {
        prefs.edit().clear().commit()
    }
}

/**
 * AndroidKeyStore AES-256-GCM 引擎：密钥在首次真实加解密时惰性生成，
 * 构造本对象不触碰 KeyStore，避免 Hilt 启动阶段失败。
 */
internal class AndroidKeyStoreAesGcmEngine(
    private val context: Context
) : AesGcmEngine {
    private val keyLock = Any()
    @Volatile
    private var cachedKey: SecretKey? = null

    private fun resolveKey(): SecretKey {
        cachedKey?.let { return it }
        return synchronized(keyLock) {
            cachedKey?.let { return@synchronized it }
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = keyStore.getEntry(KeyStoreVaultImpl.KEYSTORE_ALIAS, null) as? KeyStore.SecretKeyEntry
            val generated = existing?.secretKey ?: run {
                val spec = KeyGenParameterSpec.Builder(
                    KeyStoreVaultImpl.KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
                val generator = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES,
                    "AndroidKeyStore"
                )
                generator.init(spec)
                generator.generateKey()
            }
            cachedKey = generated
            generated
        }
    }

    @Throws(GeneralSecurityException::class)
    override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
        return try {
            encryptOnce(plaintext, aad)
        } catch (e: GeneralSecurityException) {
            if (!isInvalidKeyFailure(e)) throw e
            // 旧别名/旧密钥属性与当前 KeyGenParameterSpec 不兼容时，重建一次密钥后仅重试一次。
            dropAndRegenerateKey()
            encryptOnce(plaintext, aad)
        }
    }

    @Throws(GeneralSecurityException::class)
    private fun encryptOnce(plaintext: ByteArray, aad: ByteArray): ByteArray {
        var iv: ByteArray? = null
        var ciphertext: ByteArray? = null
        return try {
            // AndroidKeyStore 默认 isRandomizedEncryptionRequired=true，
            // ENCRYPT_MODE 严禁传入调用方 IV/GCMParameterSpec，必须由 Keystore 自身生成随机 IV。
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, resolveKey())
            val generatedIv = cipher.iv
                ?: throw GeneralSecurityException("KeyStore cipher did not generate IV")
            iv = generatedIv
            if (generatedIv.size != KeyStoreVaultImpl.IV_LENGTH_BYTES) {
                throw GeneralSecurityException("Unexpected GCM IV length: ${generatedIv.size}")
            }
            cipher.updateAAD(aad)
            ciphertext = cipher.doFinal(plaintext)
            val body = ciphertext!!
            val sealed = ByteArray(generatedIv.size + body.size)
            System.arraycopy(generatedIv, 0, sealed, 0, generatedIv.size)
            System.arraycopy(body, 0, sealed, generatedIv.size, body.size)
            sealed
        } finally {
            iv?.let { Arrays.fill(it, 0.toByte()) }
            ciphertext?.let { Arrays.fill(it, 0.toByte()) }
        }
    }

    private fun isInvalidKeyFailure(e: Throwable): Boolean {
        var cause: Throwable? = e
        var depth = 0
        while (cause != null && depth++ < 8) {
            if (cause is KeyPermanentlyInvalidatedException || cause is InvalidKeyException) return true
            cause = cause.cause
        }
        return false
    }

    private fun dropAndRegenerateKey() {
        synchronized(keyLock) {
            cachedKey = null
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (keyStore.containsAlias(KeyStoreVaultImpl.KEYSTORE_ALIAS)) {
                keyStore.deleteEntry(KeyStoreVaultImpl.KEYSTORE_ALIAS)
            }
            resolveKey()
        }
    }

    @Throws(GeneralSecurityException::class)
    override fun decrypt(sealed: ByteArray, aad: ByteArray): ByteArray {
        if (sealed.size < KeyStoreVaultImpl.IV_LENGTH_BYTES + KeyStoreVaultImpl.TAG_LENGTH_BYTES / 8) {
            throw GeneralSecurityException("sealed ciphertext too short")
        }
        val iv = sealed.copyOfRange(0, KeyStoreVaultImpl.IV_LENGTH_BYTES)
        val ciphertext = sealed.copyOfRange(KeyStoreVaultImpl.IV_LENGTH_BYTES, sealed.size)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, resolveKey(), GCMParameterSpec(KeyStoreVaultImpl.TAG_LENGTH_BITS, iv))
            cipher.updateAAD(aad)
            cipher.doFinal(ciphertext)
        } finally {
            Arrays.fill(iv, 0.toByte())
            Arrays.fill(ciphertext, 0.toByte())
        }
    }
}

/**
 * 纯 Android 11+ 标准库实现：AndroidKeyStore AES-256-GCM + 私有 SharedPreferences。
 *
 * 安全约束：
 * - SharedPreferences(`insitu_byok_secrets`) 只落 Base64(IV || 密文 || tag) 与版本/时间/状态元数据，绝无明文 Key；
 * - AAD 精确绑定 Provider ID：`insitu.provider.<providerId>.api_key.v1`，防密文跨 Provider 偷换；
 * - 所有 SharedPreferences IO 严格限定在 Dispatchers.IO；
 * - 解密失败统一降级为 NEEDS_REENTRY 并返回 NeedsReentry，不崩溃、不清空其它配置；
 * - 所有中间 ByteArray / CharArray 在 finally 中清零；不打印任何密钥相关日志。
 */
class KeyStoreVaultImpl internal constructor(
    private val store: KeyValueStore,
    private val engineProvider: () -> AesGcmEngine,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : KeyStoreVault {

    constructor(
        store: KeyValueStore,
        engine: AesGcmEngine,
        clockMs: () -> Long = { System.currentTimeMillis() }
    ) : this(store = store, engineProvider = { engine }, clockMs = clockMs)

    private val readMutex = Mutex()
    private val engineInitLock = Any()
    @Volatile
    private var cachedEngine: AesGcmEngine? = null

    /** 首次真实加解密时才初始化引擎，失败返回 null 由调用方安全降级。 */
    private fun resolveEngine(): AesGcmEngine? {
        cachedEngine?.let { return it }
        return synchronized(engineInitLock) {
            cachedEngine?.let { return@synchronized it }
            val resolved = try {
                engineProvider()
            } catch (_: Exception) {
                null
            }
            if (resolved != null) cachedEngine = resolved
            resolved
        }
    }

    override suspend fun saveProviderKey(providerId: String, plaintextKey: CharArray): Boolean {
        if (providerId.isBlank()) {
            Arrays.fill(plaintextKey, '\u0000')
            return false
        }
        return withContext(Dispatchers.IO) {
            val engine = resolveEngine()
            if (engine == null) {
                Arrays.fill(plaintextKey, '\u0000')
                return@withContext false
            }
            var keyBytes = ByteArray(0)
            try {
                val trimmedChars = trimAndWipeInput(plaintextKey)
                try {
                    if (trimmedChars.isEmpty()) return@withContext false
                    keyBytes = encodeUtf8(trimmedChars)
                } finally {
                    Arrays.fill(trimmedChars, '\u0000')
                }
                if (keyBytes.isEmpty()) return@withContext false

                val sealed = try {
                    engine.encrypt(keyBytes, aadFor(providerId))
                } finally {
                    Arrays.fill(keyBytes, 0.toByte())
                }
                val encoded = try {
                    Base64.getEncoder().encodeToString(sealed)
                } finally {
                    Arrays.fill(sealed, 0.toByte())
                }
                store.putString("secret_ct_$providerId", encoded)
                store.putLong("secret_ver_$providerId", store.getLong("secret_ver_$providerId", 0L) + 1L)
                store.putLong("secret_created_$providerId", clockMs())
                store.remove("secret_status_$providerId")
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 仅记录异常类型与消息用于真机诊断，绝不输出任何密钥明文或密文。
                android.util.Log.w(
                    KeyStoreVault::class.java.simpleName,
                    "saveProviderKey failed: ${e.javaClass.simpleName}: ${e.message}"
                )
                false
            } finally {
                Arrays.fill(keyBytes, 0.toByte())
                Arrays.fill(plaintextKey, '\u0000')
            }
        }
    }

    override suspend fun readProviderKey(providerId: String): SecretReadResult =
        withContext(Dispatchers.IO) {
            val result: SecretReadResult = readMutex.withLock {
                val encoded = store.getString("secret_ct_$providerId")
                    ?: return@withLock SecretReadResult.Missing
                if (store.getString("secret_status_$providerId") == STATUS_NEEDS_REENTRY) {
                    return@withLock SecretReadResult.NeedsReentry("密钥解密失败或 Keystore 已重置，请重新输入 API Key")
                }
                val sealed = try {
                    Base64.getDecoder().decode(encoded)
                } catch (_: IllegalArgumentException) {
                    markNeedsReentry(providerId)
                    return@withLock SecretReadResult.NeedsReentry("密钥密文损坏，请重新输入 API Key")
                }
                var plaintext = ByteArray(0)
                try {
                    val engine = resolveEngine()
                        ?: return@withLock SecretReadResult.NeedsReentry("本地密钥引擎初始化失败，请重新输入 API Key")
                    plaintext = try {
                        engine.decrypt(sealed, aadFor(providerId))
                    } catch (_: GeneralSecurityException) {
                        markNeedsReentry(providerId)
                        return@withLock SecretReadResult.NeedsReentry("无法验证密钥完整性或 Keystore 已变更，请重新输入 API Key")
                    }
                    try {
                        SecretReadResult.Found(decodeUtf8(plaintext))
                    } catch (_: Exception) {
                        markNeedsReentry(providerId)
                        SecretReadResult.NeedsReentry("密钥明文编码损坏，请重新输入 API Key")
                    }
                } finally {
                    Arrays.fill(sealed, 0.toByte())
                    Arrays.fill(plaintext, 0.toByte())
                }
            }
            when (result) {
                SecretReadResult.Missing -> runCatching {
                    android.util.Log.w(
                        KeyStoreVault::class.java.simpleName,
                        "readProviderKey Missing: providerId=$providerId"
                    )
                }
                is SecretReadResult.NeedsReentry -> runCatching {
                    android.util.Log.w(
                        KeyStoreVault::class.java.simpleName,
                        "readProviderKey NeedsReentry: providerId=$providerId, reason=${result.reason}"
                    )
                }
                is SecretReadResult.Found -> Unit
            }
            result
        }

    override suspend fun hasActiveKey(providerId: String): Boolean = withContext(Dispatchers.IO) {
        store.getString("secret_ct_$providerId") != null &&
            store.getString("secret_status_$providerId") != STATUS_NEEDS_REENTRY
    }

    override suspend fun deleteProviderKey(providerId: String) = withContext(Dispatchers.IO) {
        removeProviderEntries(providerId)
    }

    override suspend fun clearAllKeys() = withContext(Dispatchers.IO) {
        store.clear()
    }

    private fun markNeedsReentry(providerId: String) {
        store.putString("secret_status_$providerId", STATUS_NEEDS_REENTRY)
    }

    private fun removeProviderEntries(providerId: String) {
        store.remove("secret_ct_$providerId")
        store.remove("secret_ver_$providerId")
        store.remove("secret_created_$providerId")
        store.remove("secret_status_$providerId")
    }

    private fun aadFor(providerId: String): ByteArray =
        "insitu.provider.$providerId.api_key.v1".toByteArray(Charsets.UTF_8)

    /** 去掉首尾空白并返回新 CharArray；无论成功失败都立即清零调用方传入的原数组。 */
    private fun trimAndWipeInput(input: CharArray): CharArray {
        try {
            var start = 0
            var end = input.size
            while (start < end && input[start].isWhitespace()) start++
            while (end > start && input[end - 1].isWhitespace()) end--
            return input.copyOfRange(start, end)
        } finally {
            Arrays.fill(input, '\u0000')
        }
    }

    /** 直接按 UTF-8 把 CharArray 编码为 ByteArray，不经过不可变的 String 中转。 */
    private fun encodeUtf8(chars: CharArray): ByteArray {
        val encoded = Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(chars))
        val bytes = ByteArray(encoded.remaining())
        encoded.get(bytes)
        if (encoded.hasArray()) {
            Arrays.fill(encoded.array(), 0.toByte())
        }
        return bytes
    }

    /** 直接按 UTF-8 把 ByteArray 解码为 CharArray，不经过不可变的 String 中转。 */
    private fun decodeUtf8(bytes: ByteArray): CharArray {
        val decoded = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes))
        val chars = CharArray(decoded.remaining())
        decoded.get(chars)
        if (decoded.hasArray()) {
            Arrays.fill(decoded.array(), '\u0000')
        }
        return chars
    }

    companion object {
        /** 独立 v2 别名，避免与旧 Tink `insitu_master_key` 及旧 KeyProperties 冲突。 */
        const val KEYSTORE_ALIAS: String = "insitu_byok_aes_gcm_v2"
        const val PREF_FILE_NAME: String = "insitu_byok_secrets"
        const val IV_LENGTH_BYTES: Int = 12
        const val TAG_LENGTH_BITS: Int = 128
        const val TAG_LENGTH_BYTES: Int = TAG_LENGTH_BITS / 8
        private const val STATUS_NEEDS_REENTRY: String = "NEEDS_REENTRY"

        /**
         * 生产构造：仅绑定私有 SharedPreferences 与惰性 KeyStore 引擎工厂；
         * 不触碰 AndroidKeyStore / SharedPreferences IO，Hilt 启动阶段绝不因 Keystore 异常崩溃。
         */
        fun create(context: Context): KeyStoreVaultImpl {
            val appContext = context.applicationContext
            return KeyStoreVaultImpl(
                store = SharedPrefsKeyValueStore(appContext),
                engineProvider = { AndroidKeyStoreAesGcmEngine(appContext) }
            )
        }

        /** 仅用于「重置应用」：清除 Android Keystore 中的主密钥别名。 */
        fun deleteMasterKeyAlias() {
            val keyStore = KeyStore.getInstance("AndroidKeyStore")
            keyStore.load(null)
            if (keyStore.containsAlias(KEYSTORE_ALIAS)) {
                keyStore.deleteEntry(KEYSTORE_ALIAS)
            }
        }
    }
}
