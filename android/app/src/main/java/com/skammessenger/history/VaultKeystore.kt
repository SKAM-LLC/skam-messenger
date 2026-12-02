package com.skammessenger.history

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal enum class VaultKeyRole { READ, PEPPER, WRITER, ALLOCATION }

/** Lookup never recreates a missing existing key. Provisioning and erasure are explicit. */
internal class VaultKeystore(private val context: Context) {
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    fun contains(alias: String) = store().containsAlias(alias)
    /** An "unlocked" answer serves for
     * 250 ms; "locked" is never kept - it is asked again every time. */
    @Volatile private var unlockedAt = 0L
    fun deviceUnlocked(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (unlockedAt != 0L && now - unlockedAt in 0..249) return true
        val unlocked = !context.getSystemService(KeyguardManager::class.java).isDeviceLocked
        unlockedAt = if (unlocked) now else 0L
        return unlocked
    }
    fun recommendedMode(): HistoryProtection =
        if (Build.VERSION.SDK_INT >= 35 && context.getSystemService(KeyguardManager::class.java).isDeviceSecure)
            HistoryProtection.KEYSTORE_UNLOCKED else HistoryProtection.KEYSTORE_BASE
    fun create(alias: String, role: VaultKeyRole, mode: HistoryProtection) {
        VaultFormat.id(alias)
        demand(!contains(alias), VaultError.CONFLICT)
        val aes = role == VaultKeyRole.READ || role == VaultKeyRole.ALLOCATION
        val algorithm = if (aes) KeyProperties.KEY_ALGORITHM_AES else KeyProperties.KEY_ALGORITHM_HMAC_SHA256
        val purposes = if (aes) KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            else KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
        val spec = KeyGenParameterSpec.Builder(alias, purposes).setKeySize(256)
        if (aes) {
            spec.setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            if (mode == HistoryProtection.KEYSTORE_UNLOCKED) {
                if (Build.VERSION.SDK_INT < 35) throw VaultException(VaultError.LOCKED)
                demand(deviceUnlocked(), VaultError.LOCKED)
                spec.setUnlockedDeviceRequired(true)
            }
        } else spec.setDigests(KeyProperties.DIGEST_SHA256)
        KeyGenerator.getInstance(algorithm, "AndroidKeyStore").apply { init(spec.build()) }.generateKey()
    }
    private fun key(alias: String): SecretKey {
        VaultFormat.id(alias)
        return (store().getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey
            ?: throw VaultException(VaultError.UNAVAILABLE)
    }
    fun wrap(alias: String, plain: ByteArray, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(alias)) // Provider generates a fresh IV.
        cipher.updateAAD(aad)
        return cipher.iv + cipher.doFinal(plain)
    }
    fun unwrap(alias: String, packed: ByteArray, aad: ByteArray): ByteArray {
        demand(packed.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(alias), GCMParameterSpec(128, packed.copyOfRange(0, 12)))
        cipher.updateAAD(aad)
        return cipher.doFinal(packed, 12, packed.size - 12)
    }
    fun mac(alias: String, body: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(key(alias)); doFinal(body)
    }
    fun delete(alias: String) { VaultFormat.id(alias); store().deleteEntry(alias); demand(!contains(alias), VaultError.UNAVAILABLE) }
}
