package io.github.herdlink.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Host credentials never leave app-private storage except for the authenticated protocol. */
internal class CredentialStore(context: Context) {
    private val preferences = context.getSharedPreferences("herdlink-v1", Context.MODE_PRIVATE)
    private val alias = "herdlink-credentials-v1"
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build())
            generateKey()
        }
    }
    @Synchronized
    fun load(): List<HostProfile> {
        val stored = preferences.getString("profiles", null) ?: return emptyList()
        val bytes = unb64(stored)
        require(bytes.size in 29..(1024 * 1024))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        cipher.updateAAD(alias.toByteArray())
        val clear = cipher.doFinal(bytes, 12, bytes.size - 12)
        return try {
            val a = JSONArray(String(clear, Charsets.UTF_8))
            require(a.length() <= 64)
            (0 until a.length()).map { HostProfile.decode(a.getJSONObject(it)) }
        } finally { clear.fill(0) }
    }
    @Synchronized
    fun save(profiles: List<HostProfile>) {
        require(profiles.size <= 64)
        val a = JSONArray().apply { profiles.forEach { put(it.encode()) } }
        val clear = a.toString().toByteArray(Charsets.UTF_8)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            cipher.updateAAD(alias.toByteArray())
            check(cipher.iv.size == 12)
            val encrypted = cipher.iv + cipher.doFinal(clear)
            check(preferences.edit().putString("profiles", b64(encrypted)).commit()) {
                "Unable to save credentials"
            }
        } finally { clear.fill(0) }
    }
    @Synchronized
    fun upsert(profile: HostProfile) {
        val old = load()
        save(old.filterNot { it.hostId == profile.hostId } + profile.copy(pairingToken = null))
    }

    @Synchronized
    fun remove(hostId: String) {
        save(load().filterNot { it.hostId == hostId })
    }
}
