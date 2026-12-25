// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed AndroidKeyStore (`AES/GCM/NoPadding`, 256-bit) BYOK secret vault stored in
 * dedicated `harmony_secrets.xml` (excluded from cloud backup & device transfer via
 * `backup_rules.xml` and `data_extraction_rules.xml`).
 *
 * Uses native AndroidKeyStore directly (ZERO deprecated `EncryptedSharedPreferences` dependency)
 * with graceful corruption recovery if an OEM keystore resets.
 */
class SecureKeyVault(
    private val prefs: SharedPreferences,
    private val keyProvider: () -> SecretKey? = { loadOrCreateAndroidKeystoreKey() },
) {
    constructor(context: Context) : this(
        prefs = context.applicationContext.getSharedPreferences(SECRETS_PREFS_NAME, Context.MODE_PRIVATE),
    )

    fun putSecret(key: String, rawValue: String): Boolean {
        val trimmed = rawValue.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove(key).apply()
            return true
        }
        repeat(2) { attempt ->
            val secretKey = keyProvider() ?: return false
            try {
                val encrypted = encryptToBase64(secretKey, trimmed)
                prefs.edit().putString(key, encrypted).apply()
                return true
            } catch (t: Throwable) {
                val invalidated = t is KeyPermanentlyInvalidatedException || t is InvalidKeyException
                if (invalidated && attempt == 0) {
                    deleteAndInvalidateKeystoreKey()
                } else {
                    return false
                }
            }
        }
        return false
    }

    fun getSecret(key: String): String {
        val stored = prefs.getString(key, null) ?: return ""
        if (stored.isBlank()) return ""
        val secretKey = runCatching { keyProvider() }.getOrNull() ?: return ""
        return when (val res = decryptDetailed(secretKey, stored)) {
            is DecryptOutcome.Success -> res.plaintext
            DecryptOutcome.PermanentCorruption -> {
                // Only remove stored ciphertext on definitive tamper/corruption or permanent key invalidation;
                // NEVER permanently destroy saved secrets on transient KeyStore/Binder/Direct-Boot errors!
                prefs.edit().remove(key).apply()
                ""
            }
            DecryptOutcome.TransientFailure -> ""
        }
    }

    fun clearSecret(key: String) {
        prefs.edit().remove(key).apply()
    }

    fun hasSecret(key: String): Boolean = getSecret(key).isNotBlank()

    companion object {
        const val SECRETS_PREFS_NAME = "harmony_secrets"
        const val SECRETS_PREFS_FILE = "harmony_secrets.xml"
        const val KEY_TAVILY_API_KEY = "tavily_api_key"

        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "harmony_byok_aes256_gcm_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LEN_BYTES = 12
        private const val GCM_TAG_LEN_BITS = 128
        private const val KEY_SIZE_BITS = 256

        private val keystoreLock = Any()

        @Volatile
        private var cachedKeystoreSecretKey: SecretKey? = null

        private fun loadOrCreateAndroidKeystoreKey(): SecretKey? {
            cachedKeystoreSecretKey?.let { return it }
            synchronized(keystoreLock) {
                cachedKeystoreSecretKey?.let { return it }
                val loaded = runCatching {
                    val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                    (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return@runCatching it }
                    val spec = KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(KEY_SIZE_BITS)
                        .setRandomizedEncryptionRequired(true)
                        .build()
                    val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                    gen.init(spec)
                    gen.generateKey()
                }.getOrNull()
                if (loaded != null) {
                    cachedKeystoreSecretKey = loaded
                }
                return loaded
            }
        }

        internal fun invalidateCachedKeystoreKey() {
            cachedKeystoreSecretKey = null
        }

        internal fun deleteAndInvalidateKeystoreKey() {
            synchronized(keystoreLock) {
                cachedKeystoreSecretKey = null
                runCatching {
                    val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                    if (ks.containsAlias(KEY_ALIAS)) {
                        ks.deleteEntry(KEY_ALIAS)
                    }
                }
            }
        }

        /**
         * Pure JVM-testable AES-GCM-256 encryption returning Base64(`12-byte IV || ciphertext+tag`).
         */
        fun encryptToBase64(
            secretKey: SecretKey,
            plaintext: String,
            explicitIv: ByteArray? = null,
        ): String {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            if (explicitIv != null) {
                cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_LEN_BITS, explicitIv))
            } else {
                // AndroidKeyStore with randomizedEncryptionRequired generates its own secure 12-byte IV
                cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            }
            val iv = cipher.iv
            require(iv.size == GCM_IV_LEN_BYTES) { "Unexpected GCM IV length: ${iv.size}" }
            val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(GCM_IV_LEN_BYTES + ct.size)
            System.arraycopy(iv, 0, combined, 0, GCM_IV_LEN_BYTES)
            System.arraycopy(ct, 0, combined, GCM_IV_LEN_BYTES, ct.size)
            return Base64.getEncoder().encodeToString(combined)
        }

        internal sealed interface DecryptOutcome {
            data class Success(val plaintext: String) : DecryptOutcome
            data object PermanentCorruption : DecryptOutcome
            data object TransientFailure : DecryptOutcome
        }

        internal fun decryptDetailed(secretKey: SecretKey, encoded: String): DecryptOutcome {
            val combined = try {
                Base64.getDecoder().decode(encoded.trim())
            } catch (_: IllegalArgumentException) {
                return DecryptOutcome.PermanentCorruption
            }
            if (combined.size <= GCM_IV_LEN_BYTES + 16) {
                return DecryptOutcome.PermanentCorruption
            }
            return try {
                val iv = combined.copyOfRange(0, GCM_IV_LEN_BYTES)
                val ct = combined.copyOfRange(GCM_IV_LEN_BYTES, combined.size)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_LEN_BITS, iv))
                DecryptOutcome.Success(String(cipher.doFinal(ct), Charsets.UTF_8))
            } catch (t: Throwable) {
                val isPermanent = t is AEADBadTagException ||
                    t is IllegalArgumentException ||
                    t is KeyPermanentlyInvalidatedException ||
                    t is InvalidKeyException
                if (t is KeyPermanentlyInvalidatedException || t is InvalidKeyException) {
                    deleteAndInvalidateKeystoreKey()
                }
                if (isPermanent) DecryptOutcome.PermanentCorruption else DecryptOutcome.TransientFailure
            }
        }

        /**
         * Pure JVM-testable AES-GCM-256 decryption; returns `null` cleanly on any tamper/reset error.
         */
        fun decryptFromBase64(secretKey: SecretKey, encoded: String): String? =
            (decryptDetailed(secretKey, encoded) as? DecryptOutcome.Success)?.plaintext

        fun generateRandomIv(): ByteArray = ByteArray(GCM_IV_LEN_BYTES).also { SecureRandom().nextBytes(it) }

        /**
         * Safe key masking for UI badges and diagnostics (NEVER exposes raw API keys).
         * Example: `tvly-dev-abcdef1234` -> `tvly-••••1234`.
         */
        fun maskApiKey(rawKey: String): String {
            val t = rawKey.trim()
            if (t.isEmpty()) return ""
            if (t.startsWith("tvly-", ignoreCase = true) && t.length >= 11) {
                return "tvly-••••${t.takeLast(4)}"
            }
            if (t.length >= 8) {
                return "${t.take(4)}••••${t.takeLast(4)}"
            }
            return "••••"
        }
    }
}
