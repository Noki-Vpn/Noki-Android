package com.noki.vpn.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class SettingsCipher {
    fun encrypt(plainText: String): String = try {
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        JSONObject()
            .put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put(
                "ciphertext",
                Base64.encodeToString(cipher.doFinal(plainText.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP),
            )
            .toString()
    } catch (error: SettingsUnavailableException) {
        throw error
    } catch (_: Exception) {
        throw SettingsUnavailableException(SettingsUnavailableException.Reason.UNAVAILABLE)
    }

    fun decrypt(payload: String): String? = runCatching { decryptExisting(payload) }.getOrNull()

    fun decryptExisting(payload: String): String {
        val (iv, encrypted) = try {
            val json = JSONObject(payload)
            Base64.decode(json.getString("iv"), Base64.NO_WRAP) to
                Base64.decode(json.getString("ciphertext"), Base64.NO_WRAP)
        } catch (_: Exception) {
            throw SettingsUnavailableException(SettingsUnavailableException.Reason.CORRUPT)
        }
        try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val key = (keyStore.getEntry(KEYSTORE_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
                ?: throw SettingsUnavailableException(SettingsUnavailableException.Reason.UNAVAILABLE)
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            return String(cipher.doFinal(encrypted), Charsets.UTF_8)
        } catch (error: SettingsUnavailableException) {
            throw error
        } catch (_: javax.crypto.AEADBadTagException) {
            throw SettingsUnavailableException(SettingsUnavailableException.Reason.CORRUPT)
        } catch (_: Exception) {
            throw SettingsUnavailableException(SettingsUnavailableException.Reason.UNAVAILABLE)
        }
    }

    private fun getOrCreateSecretKey(): SecretKey = synchronized(KEY_CREATION_LOCK) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEYSTORE_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey?.let { return@synchronized it }
        if (keyStore.containsAlias(KEYSTORE_ALIAS)) {
            throw SettingsUnavailableException(SettingsUnavailableException.Reason.UNAVAILABLE)
        }
        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        keyGenerator.init(
            KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        keyGenerator.generateKey()
    }

    companion object {
        private val KEY_CREATION_LOCK = Any()
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val KEYSTORE_ALIAS = "noki_settings_aes"
    }
}
