package com.yagay.ycoda

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class PluginSecrets(context: Context, private val plugin: PluginPackage) {
    private val scope = plugin.id + ":" + (plugin.signerFingerprint ?: "unsigned")
    private val values = context.getSharedPreferences("plugin-secrets-$scope", Context.MODE_PRIVATE)
    private val accounts = context.getSharedPreferences("plugin-accounts-$scope", Context.MODE_PRIVATE)

    fun get(slot: String): String? {
        checkSlot(slot)
        return read(values, slot, slot)
    }

    fun set(slot: String, value: String?) {
        checkSlot(slot)
        write(values, slot, slot, value)
    }

    fun account(source: String): String? = read(accounts, source, "account:$source")

    fun storeAccount(source: String, value: String?) = write(accounts, source, "account:$source", value)

    private fun read(prefs: SharedPreferences, slot: String, aad: String): String? {
        val stored = prefs.getString(slot, null) ?: return null
        val data = Base64.getDecoder().decode(stored)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, IV_LENGTH))
        cipher.updateAAD("$scope:$aad".encodeToByteArray())
        return cipher.doFinal(data, IV_LENGTH, data.size - IV_LENGTH).decodeToString(throwOnInvalidSequence = true)
    }

    private fun write(prefs: SharedPreferences, slot: String, aad: String, value: String?) {
        if (value == null) {
            check(prefs.edit().remove(slot).commit())
            return
        }
        val input = value.encodeToByteArray()
        require(input.size <= 65_536) { "Plugin secret exceeds size limit" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        check(cipher.iv.size == IV_LENGTH)
        cipher.updateAAD("$scope:$aad".encodeToByteArray())
        val encrypted = Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(input))
        check(prefs.edit().putString(slot, encrypted).commit())
    }

    private fun checkSlot(slot: String) {
        val slots = plugin.manifest.optJSONArray("secrets")
        check(plugin.allowed("secrets") && slots != null && (0 until slots.length()).any { slots.getString(it) == slot }) {
            "Plugin secret slot is not declared"
        }
    }

    private fun key(): SecretKey = synchronized(keyLock) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "ycoda.plugin." + scope
        (store.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
            generateKey()
        }
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LENGTH = 12
        val keyLock = Any()
    }
}
