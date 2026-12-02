package com.skammessenger.history

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Keystore key of the biometric convenience unlock (DURESS-LOCK-AND-VAULTS-SPEC §4): AES-256-GCM, every use
 * needs a STRONG biometric — never the device credential, so the phone's own PIN cannot open an account — and
 * enrolling a new fingerprint invalidates it (reported as STALE). Tests substitute a key without
 * authentication; the vault logic around it is the same. */
internal interface VaultBiometricKeys {
    fun create(alias: String)
    fun encryptCipher(alias: String): Cipher
    fun decryptCipher(alias: String, iv: ByteArray): Cipher
    fun contains(alias: String): Boolean
    fun delete(alias: String)

    class System : VaultBiometricKeys {
        private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        override fun contains(alias: String) = store().containsAlias(alias)
        override fun create(alias: String) {
            VaultFormat.id(alias)
            if (Build.VERSION.SDK_INT < 30) throw VaultException(VaultError.UNAVAILABLE)
            demand(!contains(alias), VaultError.CONFLICT)
            generate(alias)
        }
        @RequiresApi(30)
        private fun generate(alias: String) {
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                .setInvalidatedByBiometricEnrollment(true)
                .build()
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
        }
        private fun key(alias: String): SecretKey {
            VaultFormat.id(alias)
            return (store().getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey
                ?: throw VaultException(VaultError.UNAVAILABLE)
        }
        private fun cipher(init: (Cipher) -> Unit): Cipher = try {
            Cipher.getInstance("AES/GCM/NoPadding").also(init)
        } catch (_: KeyPermanentlyInvalidatedException) { throw VaultException(VaultError.STALE) }
        override fun encryptCipher(alias: String) = cipher { it.init(Cipher.ENCRYPT_MODE, key(alias)) }
        override fun decryptCipher(alias: String, iv: ByteArray) =
            cipher { it.init(Cipher.DECRYPT_MODE, key(alias), GCMParameterSpec(128, iv)) }
        override fun delete(alias: String) {
            VaultFormat.id(alias); store().deleteEntry(alias); demand(!contains(alias), VaultError.UNAVAILABLE)
        }
    }
}
