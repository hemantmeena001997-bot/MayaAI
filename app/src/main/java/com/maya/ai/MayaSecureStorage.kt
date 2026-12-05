package com.maya.ai

import android.content.Context
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts MAYA's locally persisted reply using an AES-256 key held by Android Keystore.
 * If encryption/decryption fails, data is not written or returned in plaintext.
 */
object MayaSecureStorage {
    private const val KEY_ALIAS = "maya_local_data_aes_v1"
    private const val PREFS = "maya_secure_data"
    private const val VALUE_KEY = "last_reply_v1"
    private const val API_TOKEN_KEY = "worker_api_token_v1"
    private const val LEGACY_PREFS = "maya_data"
    private const val LEGACY_KEY = "last_reply"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LENGTH = 12
    private const val TAG_LENGTH_BITS = 128

    @Synchronized
    fun saveLastReply(context: Context, value: String) {
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val encrypted = cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8))
            val payload = cipher.iv + encrypted
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(VALUE_KEY, Base64.encodeToString(payload, Base64.NO_WRAP))
                .apply()
        } catch (_: Exception) {
            // Fail closed: never fall back to plaintext storage.
        }
    }

    @Synchronized
    fun getLastReply(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val encoded = prefs.getString(VALUE_KEY, null)
        if (!encoded.isNullOrBlank()) {
            return try {
                val payload = Base64.decode(encoded, Base64.NO_WRAP)
                if (payload.size <= IV_LENGTH) return null
                val iv = payload.copyOfRange(0, IV_LENGTH)
                val ciphertext = payload.copyOfRange(IV_LENGTH, payload.size)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    getOrCreateKey(),
                    GCMParameterSpec(TAG_LENGTH_BITS, iv)
                )
                String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
            } catch (_: Exception) {
                null
            }
        }

        // One-time migration from the old unencrypted preference, then remove it.
        val legacy = context.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
        val oldValue = legacy.getString(LEGACY_KEY, null)
        if (!oldValue.isNullOrBlank()) {
            saveLastReply(context, oldValue)
            legacy.edit().remove(LEGACY_KEY).apply()
        }
        return oldValue
    }


    @Synchronized
    fun saveApiToken(context: Context, value: String): Boolean {
        if (value.isBlank() || value.length > 512) return false
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val encrypted = cipher.doFinal(value.trim().toByteArray(StandardCharsets.UTF_8))
            val payload = cipher.iv + encrypted
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(API_TOKEN_KEY, Base64.encodeToString(payload, Base64.NO_WRAP))
                .commit()
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    fun getApiToken(context: Context): String? {
        return try {
            val encoded = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(API_TOKEN_KEY, null) ?: return null
            val payload = Base64.decode(encoded, Base64.NO_WRAP)
            if (payload.size <= IV_LENGTH) return null
            val iv = payload.copyOfRange(0, IV_LENGTH)
            val ciphertext = payload.copyOfRange(IV_LENGTH, payload.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_LENGTH_BITS, iv))
            String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8).takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(
            "AES",
            "AndroidKeyStore"
        )
        val spec = android.security.keystore.KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                android.security.keystore.KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }
}
