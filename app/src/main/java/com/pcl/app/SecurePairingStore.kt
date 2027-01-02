package com.pcl.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Only Android Keystore-wrapped pairing secrets are persisted. Each secret is bound to the selected peer. */
internal object SecurePairingStore {
    private const val ALIAS = "pcl_secure_pairing_wrap_v1"
    private const val PREFIX = "secure_pairing_v1_"
    private const val FLAGS = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
    private fun pref(peer: String): String {
        val normalized = peer.uppercase(Locale.ROOT)
        require(normalized.matches(Regex("[0-9A-F]{2}(:[0-9A-F]{2}){5}")))
        return PREFIX + normalized
    }
    private fun key(create: Boolean): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getKey(ALIAS, null) as? SecretKey
        if (existing != null) return existing
        if (!create) throw IOException("Secure pairing key missing")
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build())
        }.generateKey()
    }
    fun configured(context: Context, peer: String): Boolean = Prefs.of(context).contains(pref(peer))

    @Synchronized fun generate(context: Context, peer: String): String {
        val raw = ByteArray(32)
        SecureRandom().nextBytes(raw)
        return try {
            save(context, peer, raw)
            Base64.encodeToString(raw, FLAGS)
        } finally { raw.fill(0) }
    }

    @Synchronized fun install(context: Context, peer: String, code: String) {
        val clean = code.trim()
        if (clean.length != 43 || !clean.matches(Regex("[A-Za-z0-9_-]{43}")))
            throw IOException("Enter the complete 43-character pairing key")
        val raw = try { Base64.decode(clean, FLAGS) } catch (_: IllegalArgumentException) {
            throw IOException("Invalid pairing key")
        }
        try {
            if (raw.size != 32 || raw.all { it == 0.toByte() } || Base64.encodeToString(raw, FLAGS) != clean)
                throw IOException("Invalid pairing key")
            save(context, peer, raw)
        } finally { raw.fill(0) }
    }

    private fun save(context: Context, peer: String, raw: ByteArray) {
        val name = pref(peer)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
        val iv = cipher.iv
        if (iv.size != 12) throw IOException("Unsupported key storage")
        val sealed = cipher.doFinal(raw)
        if (sealed.size != 48 || !Prefs.of(context).edit()
                .putString(name, Base64.encodeToString(iv + sealed, FLAGS)).commit())
            throw IOException("Unable to save secure pairing")
    }

    /** Null ONLY if the owner has not enabled the extra encryption layer. Corruption fails closed. */
    @Synchronized fun load(context: Context, peer: String): ByteArray? {
        val name = pref(peer)
        val prefs = Prefs.of(context)
        if (!prefs.contains(name)) return null
        try {
            val blob = Base64.decode(prefs.getString(name, null) ?: throw IOException("Missing secure pairing"), FLAGS)
            if (blob.size != 60) throw IOException("Invalid stored pairing")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
            cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
            val raw = cipher.doFinal(blob, 12, 48)
            if (raw.size != 32 || raw.all { it == 0.toByte() }) {
                raw.fill(0)
                throw IOException("Invalid stored pairing")
            }
            return raw
        } catch (_: Exception) {
            throw IOException("Secure pairing unavailable; re-pair both phones")
        }
    }

    @Synchronized fun clear(context: Context, peer: String) {
        if (!Prefs.of(context).edit().remove(pref(peer)).commit()) throw IOException("Unable to clear secure pairing")
    }
}
