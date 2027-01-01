package com.akhm.app.hub

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.akhm.app.util.AkhmLogger
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores the optional Hugging Face read token encrypted with an Android Keystore AES-256-GCM key.
 * The token is never logged, never backed up (allowBackup=false + dataExtractionRules), and can be cleared anytime.
 */
object HfTokenStore {
    private const val PREFS_NAME = "khan_hf_secure_prefs"
    private const val KEY_TOKEN_ENC = "hf_token_gcm_v1"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "khan_ai_hf_token_key_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128

    private fun getOrCreateKey(): SecretKey? {
        return runCatching {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing

            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            gen.init(spec)
            gen.generateKey()
        }.onFailure {
            AkhmLogger.logError("HfTokenStore", "Keystore key initialization failed", it)
        }.getOrNull()
    }

    fun saveToken(context: Context, token: String): Boolean {
        val trimmed = token.trim()
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (trimmed.isEmpty()) {
            prefs.edit().remove(KEY_TOKEN_ENC).apply()
            return true
        }
        val key = getOrCreateKey() ?: return false
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(trimmed.toByteArray(StandardCharsets.UTF_8))
            val combined = ByteArray(iv.size + ciphertext.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
            val encoded = Base64.encodeToString(combined, Base64.NO_WRAP)
            prefs.edit().putString(KEY_TOKEN_ENC, encoded).apply()
            true
        }.onFailure {
            AkhmLogger.logError("HfTokenStore", "Failed to encrypt HF token", it)
        }.getOrDefault(false)
    }

    fun loadToken(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val encoded = prefs.getString(KEY_TOKEN_ENC, null) ?: return ""
        val key = getOrCreateKey() ?: return ""
        return runCatching {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size <= GCM_IV_LEN) {
                prefs.edit().remove(KEY_TOKEN_ENC).apply()
                return ""
            }
            val iv = combined.copyOfRange(0, GCM_IV_LEN)
            val ciphertext = combined.copyOfRange(GCM_IV_LEN, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
        }.onFailure {
            // Clear invalidated or corrupted ciphertext so subsequent reads don't repeatedly fail
            prefs.edit().remove(KEY_TOKEN_ENC).apply()
            AkhmLogger.logError("HfTokenStore", "Failed to decrypt HF token; cleared invalid entry", it)
        }.getOrDefault("")
    }

    /** Fast non-decrypting presence check (avoids pulling plaintext secret onto heap or blocking on Keystore). */
    fun hasToken(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return !prefs.getString(KEY_TOKEN_ENC, null).isNullOrBlank()
    }

    fun clearToken(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_TOKEN_ENC)
            .apply()
    }
}
