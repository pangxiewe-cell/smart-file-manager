package me.insitu.files.core.data.crypto

import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Arrays
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 纯 JVM 单测：使用 javax.crypto 真实 AES-256-GCM（不依赖 AndroidKeyStore / Tink / DataStore），
 * 验证加解密往返、AAD 防偷换、惰性初始化与失败安全降级。
 */
class KeyStoreVaultTest {

    @Test
    fun `keystore alias uses fresh v2 name avoiding legacy tink collision`() {
        assertEquals("insitu_byok_aes_gcm_v2", KeyStoreVaultImpl.KEYSTORE_ALIAS)
        assertNotEquals("insitu_master_key", KeyStoreVaultImpl.KEYSTORE_ALIAS)
    }

    @Test
    fun `jvm aes gcm engine encrypt decrypt roundtrips and rejects wrong aad`() {
        val engine = JvmAesGcmEngine()
        val aad = "insitu.provider.test_provider.api_key.v1".toByteArray(Charsets.UTF_8)
        val plaintext = "sample-vault-plaintext-token-001".toByteArray(Charsets.UTF_8)
        val sealed = try {
            engine.encrypt(plaintext, aad)
        } finally {
            Arrays.fill(plaintext, 0.toByte())
        }
        assertFalse(sealed.contentEquals("sample-vault-plaintext-token-001".toByteArray(Charsets.UTF_8)))
        assertTrue(sealed.size >= KeyStoreVaultImpl.IV_LENGTH_BYTES + KeyStoreVaultImpl.TAG_LENGTH_BITS / 8)

        val recovered = engine.decrypt(sealed, aad)
        try {
            assertEquals("sample-vault-plaintext-token-001", String(recovered, Charsets.UTF_8))
        } finally {
            Arrays.fill(recovered, 0.toByte())
        }

        val wrongAad = "insitu.provider.other_provider.api_key.v1".toByteArray(Charsets.UTF_8)
        assertThrows(GeneralSecurityException::class.java) { engine.decrypt(sealed, wrongAad) }
        Arrays.fill(sealed, 0.toByte())
    }

    @Test
    fun `vault saves and reads provider key with real aes gcm and wipes input`() = runBlocking {
        val store = InMemoryKeyValueStore()
        val vault = KeyStoreVaultImpl(store = store, engine = JvmAesGcmEngine())

        val key = "local-only-key".toCharArray()
        assertTrue(vault.saveProviderKey("demo", key))
        assertEquals(0, key.count { it != '\u0000' }, "input CharArray must be wiped")
        assertTrue(store.getString("secret_ct_demo") != null)
        assertEquals(1L, store.getLong("secret_ver_demo", 0L))
        assertTrue(store.getLong("secret_created_demo", 0L) > 0L)
        assertNull(store.getString("secret_status_demo"))

        val result = vault.readProviderKey("demo")
        assertTrue(result is SecretReadResult.Found)
        val found = result as SecretReadResult.Found
        assertEquals("local-only-key", String(found.keyPlaintext))
        Arrays.fill(found.keyPlaintext, '\u0000')
        assertTrue(vault.hasActiveKey("demo"))
    }

    @Test
    fun `lazy engine provider is not called at construction and init failure degrades safely`() = runBlocking {
        var providerCalls = 0
        val failingVault = KeyStoreVaultImpl(
            store = InMemoryKeyValueStore(),
            engineProvider = {
                providerCalls++
                throw GeneralSecurityException("AndroidKeyStore unavailable")
            }
        )
        assertEquals(0, providerCalls, "engine must not initialize at construction")
        assertTrue(failingVault.readProviderKey("demo") is SecretReadResult.Missing)
        assertEquals(0, providerCalls, "missing secret must not trigger engine init")

        val key = "local-only-key".toCharArray()
        assertFalse(failingVault.saveProviderKey("demo", key))
        assertEquals(0, key.count { it != '\u0000' }, "input CharArray must be wiped on failure")
        assertTrue(providerCalls > 0)

        val storeWithCiphertext = InMemoryKeyValueStore()
        assertTrue(
            KeyStoreVaultImpl(storeWithCiphertext, JvmAesGcmEngine())
                .saveProviderKey("demo", "local-only-key".toCharArray())
        )

        val staleKeyVault = KeyStoreVaultImpl(
            store = storeWithCiphertext,
            engineProvider = { throw GeneralSecurityException("stale keystore alias") }
        )
        assertTrue(staleKeyVault.readProviderKey("demo") is SecretReadResult.NeedsReentry)
    }

    @Test
    fun `cross provider aad mismatch and corrupted ciphertext degrade to needs reentry`() = runBlocking {
        val store = InMemoryKeyValueStore()
        val vault = KeyStoreVaultImpl(store = store, engine = JvmAesGcmEngine())
        assertTrue(vault.saveProviderKey("provider_a", "local-only-key".toCharArray()))

        // 同一份密文被挪到另一个 provider 名下：AAD 绑定失败，不得解密成功。
        store.putString("secret_ct_provider_b", store.getString("secret_ct_provider_a")!!)
        val mismatch = vault.readProviderKey("provider_b")
        assertTrue(mismatch is SecretReadResult.NeedsReentry)
        assertFalse(vault.hasActiveKey("provider_b"))
        assertEquals("NEEDS_REENTRY", store.getString("secret_status_provider_b"))

        // 密文损坏：Base64 合法但长度不足，也应安全降级。
        store.putString("secret_ct_provider_c", "dG9vX3Nob3J0")
        assertTrue(vault.readProviderKey("provider_c") is SecretReadResult.NeedsReentry)
    }

    @Test
    fun `delete and clear remove stored secrets`() = runBlocking {
        val store = InMemoryKeyValueStore()
        val vault = KeyStoreVaultImpl(store = store, engine = JvmAesGcmEngine())
        assertTrue(vault.saveProviderKey("a", "local-only-key-a".toCharArray()))
        assertTrue(vault.saveProviderKey("b", "local-only-key-b".toCharArray()))

        vault.deleteProviderKey("a")
        assertTrue(vault.readProviderKey("a") is SecretReadResult.Missing)
        assertFalse(vault.hasActiveKey("a"))
        assertNotEquals("NEEDS_REENTRY", store.getString("secret_status_b"))

        vault.clearAllKeys()
        assertTrue(vault.readProviderKey("b") is SecretReadResult.Missing)
        assertNull(store.getString("secret_ct_b"))
    }

    /** 桌面 JVM 上的真实 AES-256-GCM 引擎（12 字节 IV + 128-bit tag + AAD）。 */
    private class JvmAesGcmEngine : AesGcmEngine {
        private val key = SecretKeySpec(ByteArray(32) { (it * 7 + 3).toByte() }, "AES")
        private val secureRandom = SecureRandom()

        override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
            val iv = ByteArray(KeyStoreVaultImpl.IV_LENGTH_BYTES)
            secureRandom.nextBytes(iv)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(KeyStoreVaultImpl.TAG_LENGTH_BITS, iv))
            cipher.updateAAD(aad)
            val body = cipher.doFinal(plaintext)
            val sealed = ByteArray(iv.size + body.size)
            System.arraycopy(iv, 0, sealed, 0, iv.size)
            System.arraycopy(body, 0, sealed, iv.size, body.size)
            Arrays.fill(body, 0.toByte())
            return sealed
        }

        override fun decrypt(sealed: ByteArray, aad: ByteArray): ByteArray {
            if (sealed.size < KeyStoreVaultImpl.IV_LENGTH_BYTES + KeyStoreVaultImpl.TAG_LENGTH_BITS / 8) {
                throw GeneralSecurityException("sealed ciphertext too short")
            }
            val iv = sealed.copyOfRange(0, KeyStoreVaultImpl.IV_LENGTH_BYTES)
            val body = sealed.copyOfRange(KeyStoreVaultImpl.IV_LENGTH_BYTES, sealed.size)
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(KeyStoreVaultImpl.TAG_LENGTH_BITS, iv))
                cipher.updateAAD(aad)
                cipher.doFinal(body)
            } finally {
                Arrays.fill(iv, 0.toByte())
                Arrays.fill(body, 0.toByte())
            }
        }
    }

    private class InMemoryKeyValueStore : KeyValueStore {
        private val strings = mutableMapOf<String, String>()
        private val longs = mutableMapOf<String, Long>()

        override fun getString(key: String): String? = strings[key]
        override fun getLong(key: String, defaultValue: Long): Long = longs[key] ?: defaultValue
        override fun putString(key: String, value: String) {
            strings[key] = value
        }
        override fun putLong(key: String, value: Long) {
            longs[key] = value
        }
        override fun remove(key: String) {
            strings.remove(key)
            longs.remove(key)
        }
        override fun clear() {
            strings.clear()
            longs.clear()
        }
    }
}
